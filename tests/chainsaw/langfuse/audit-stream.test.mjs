import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { randomUUID } from 'node:crypto';
import { fixture } from './pod-fixture.mjs';
import { bindPod, podChannel } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { listenChannel } from '../../../scripts/incident/langfuse-channel.mjs';
import { servePermit, localPatch } from '../../../scripts/incident/langfuse-local.mjs';
import { sendAudited } from '../../../scripts/incident/langfuse-audited.mjs';
import { witnessAudit } from '../../../scripts/incident/langfuse-witness.mjs';

// Run only the checked-in audit function with synthetic dependencies. Do not
// evaluate the cron entrypoint, use real environment variables or load AWS.
const source = readFileSync(new URL('../../../argoproj/langfuse/files/retention.mjs', import.meta.url), 'utf8');
const audit = source.match(/^async function audit\(\) \{[\s\S]*?^\}/m)[0];
const run = Function('process', 'report', 'chQuery', 'BUCKET', 'AuditClient', 'ListObjectsV2Command',
  'GetObjectCommand', audit + '\nreturn audit()');
process.chdir(tmpdir());
class List { constructor(input) { this.input = input; } }
class Get extends List {}

test('existing audit stream gates the socket permit and authenticated delivery', async t => {
  const a = fixture('capture','1'), b = fixture('manager','2');
  const channel = (x,y) => ({ maxRequest: 4096, maxResponse: 1, timeoutMs: 2000,
    ...podChannel(x.local, x.args.before.metadata.uid, bindPod(x.args), bindPod(y.args)) });
  let patches = 0, issued = 0, delivered = 0;
  const server = await listenChannel({ ...channel(b,a), signalReady: true }, async () => {
    delivered++; return Buffer.of(1);
  });
  const pin = { uid: 'test', resourceVersion: '1' };
  const ipc = { path: randomUUID() + '.sock', deadline: performance.now() + 5000 };
  const permit = await servePermit({ ...ipc, pin, patch: async () => {
    patches++;
    return { status: 200, body: { apiVersion: 'v1', kind: 'ConfigMap', immutable: true,
      metadata: { namespace: 'langfuse', name: 'langfuse-events-boxp-1285', uid: 'test', resourceVersion: '2' },
      data: { state: 'ready', spent: 'true' } } };
  } });
  t.after(async () => { await permit.close(); server.close(); a.local.dispose(); b.local.dispose(); });
  for (const fault of ['missing-token','short','unscanned','later-step','too-early','date-crossing',null]) {
    let reads = 0;
    const items = [1,2].map(i => ({ Key: 'events/sample' + i, ETag: '"tag"', LastModified: new Date(i),
      Size: fault === 'unscanned' && i === 1 ? 33554432 : 6 }));
    class Client {
      send(cmd) {
        if (cmd instanceof Get) {
          const item = items.find(x => x.Key === cmd.input.Key);
          if (!cmd.input.IfMatch) reads++;
          return { ...item, ContentLength: item.Size, ContentType: 'application/json', Metadata: {},
            Body: [Buffer.from('mar'), Buffer.from(fault === 'short' ? 'ke' : 'ker')] };
        }
        return cmd.input.ContinuationToken ? { Contents: [items[1]], IsTruncated: false } :
          { Contents: [items[0]], IsTruncated: true, NextContinuationToken: fault === 'missing-token' ? undefined : 'next' };
      }
      destroy() {}
    }
    const sdk = { S3Client: Client, ListObjectsV2Command: List, GetObjectCommand: Get };
    const report = { retention_days: 30, raw_event_days: 1, lifecycle: ['events/:1d'], scan_limit_reached: false };
    const witness = witnessAudit(sdk);
    const attempt = async () => {
      await run({ env: { SYNTHETIC_MARKER: 'marker', SYNTHETIC_CONTROL_MARKER: 'control' } }, report,
        async () => '{"data":[{"traces":1,"rows":1,"n":1}]}', 'langfuse', witness.S3Client, List, Get);
      await sendAudited(channel(a,b), server.port, report, fault === 'later-step', {
        now: () => Date.parse(fault === 'too-early' ? '2026-12-19T00:17Z' :
          fault === 'date-crossing' ? '2026-12-19T23:55Z' : '2026-12-19T02:00Z'),
        auditRows: witness.rows(), pin, patch: localPatch(ipc), sdk,
        issue: async () => { issued++; return { accessKeyId: 'a', secretAccessKey: 'b', sessionToken: 'c' }; },
      });
    };
    if (fault) {
      await assert.rejects(attempt());
      assert.deepEqual([patches, issued, delivered], [0,0,0], fault);
    } else {
      await attempt();
      assert.equal(reads, 2);
      assert.deepEqual(report.audit.marker_objects_s3, { scanned: 2, matches: 2, unscanned: 0 });
      assert.doesNotMatch(JSON.stringify(report), /events\/sample|sha256|"marker"/);
      assert.deepEqual([patches, issued, delivered], [1,1,1]);
    }
  }
});

test('a malformed or incomplete audit never exposes usable evidence', async () => {
  const item = { Key: 'events/a', ETag: '"one"', Size: 2, LastModified: new Date(0) };
  const page = { Contents: [item], IsTruncated: false };
  const list = new List({ Bucket: 'langfuse', Prefix: 'events/' });
  const get = new Get({ Bucket: 'langfuse', Key: item.Key });
  const make = (...values) => {
    const witness = witnessAudit({ ListObjectsV2Command: List, GetObjectCommand: Get,
      S3Client: class { send() { return values.shift(); } } });
    return { client: new witness.S3Client(), rows: witness.rows };
  };
  for (const malformed of [{ ...page, IsTruncated: true }, { ...page, NextContinuationToken: 'extra' },
    { ...page, Contents: [item, item] }, { Contents: [item] }]) {
    const { client, rows } = make(malformed);
    await assert.rejects(client.send(list), /audit evidence unavailable/);
    assert.throws(rows);
  }
  for (const fault of ['short', 'long', 'interrupted', 'invalid-etag']) {
    let closed = false;
    const Body = { destroy() { closed = true; }, async *[Symbol.asyncIterator]() {
      try {
        yield Buffer.of(1);
        if (fault !== 'short') yield Buffer.of(2,3);
      } finally { closed = true; }
    } };
    const { client, rows } = make(page, { ...item, ContentLength: 2, Metadata: {}, Body,
      ContentType: 'text/plain', ETag: fault === 'invalid-etag' ? '"two"' : item.ETag });
    await client.send(list);
    const scan = async () => {
      for await (const chunk of (await client.send(get)).Body) {
        if (fault === 'interrupted') break;
      }
    };
    if (fault === 'interrupted') await scan();
    else await assert.rejects(scan(), /audit evidence unavailable/);
    assert.equal(closed, true);
    assert.throws(rows);
  }
});

test('duplicate GET is refused before the audit client reads it again', async () => {
  const item = { Key: 'events/a', ETag: '"a"', Size: 0, LastModified: new Date(0) };
  let reads = 0;
  const witness = witnessAudit({ ListObjectsV2Command: List, GetObjectCommand: Get,
    S3Client: class { send(command) {
      if (!(command instanceof Get)) return { Contents: [item], IsTruncated: false };
      reads++;
      return { ...item, ContentLength: 0, ContentType: 'text/plain', Metadata: {}, Body: [] };
    } } });
  const client = new witness.S3Client();
  await client.send(new List({ Bucket: 'langfuse', Prefix: 'events/' }));
  const get = new Get({ Bucket: 'langfuse', Key: item.Key });
  for await (const chunk of (await client.send(get)).Body) assert.fail();
  await assert.rejects(client.send(get), /audit evidence unavailable/);
  assert.equal(reads, 1);
  assert.throws(witness.rows);
});
