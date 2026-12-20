import test from 'node:test';
import assert from 'node:assert/strict';
import { fixture } from './pod-fixture.mjs';
import { publicLine, bindPod, podChannel, sameExecution, auditPassed } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { listenChannel, exchange } from '../../../scripts/incident/langfuse-channel.mjs';
import { sendAudited } from '../../../scripts/incident/langfuse-audited.mjs';

test('only matching executions and independently authenticated public lines bind', t => {
  const a = fixture('capture', '1'), b = fixture('manager', '2');
  t.after(() => { a.local.dispose(); b.local.dispose(); });
  const self = bindPod(a.args), peer = bindPod(b.args);
  const uid = a.args.before.metadata.uid;
  assert.deepEqual(podChannel(a.local, uid, self, peer).ca, b.local.cert);
  assert.throws(() => podChannel(a.local, peer.uid, self, peer));
  assert.throws(() => podChannel(b.local, uid, self, peer));
  for (const change of [
    x => x.after.metadata.uid = peer.uid, x => x.before.metadata.deletionTimestamp = 'now',
    x => x.after.status.containerStatuses[0].restartCount++, x => x.after.status.phase = 'Succeeded',
    x => x.after.status.containerStatuses[0].containerID = 'cri-o://' + '3'.repeat(64),
    x => x.stream.filename += '.old', x => x.stream.node = 'node2', x => x.stream.stream = 'stderr',
    x => x.stream.namespace = 'elsewhere', x => x.observed.push(x.observed[0]),
    x => x.after.status.containerStatuses[1].state.terminated.exitCode = 1,
    x => x.before.status.containerStatuses[1].state.terminated.message = 'wrong',
    x => x.after.status.containerStatuses[1].restartCount++,
    x => x.after.status.containerStatuses[1].containerID = 'cri-o://' + 'e'.repeat(64),
    x => x.after.status.containerStatuses.pop(), x => x.role = 'manager',
    x => x.observed = [x.observed[0] + 'extra'],
    x => x.observed = [publicLine('capture', peer.uid, a.local.cert)],
    x => x.observed = [JSON.stringify({ ...JSON.parse(x.observed[0]), key: 'fake' })],
  ]) {
    const args = structuredClone(a.args);
    change(args);
    if (args.observed.length === 1 && args.observed[0] !== a.args.observed[0]) {
      for (const pod of [args.before, args.after])
        pod.status.containerStatuses[1].state.terminated.message = args.observed[0];
    }
    assert.throws(() => bindPod(args), /^Error: pod binding failed$/);
  }
  assert.throws(() => publicLine('capture', uid, Buffer.concat([a.local.cert, b.local.cert])));
  assert.throws(() => publicLine('capture', uid, b.local.cert));
  assert.equal(sameExecution(a.args.before, a.args.after, a.args.stream, 'retention'), true);
});

const complete = { retention_days: 30, raw_event_days: 1, lifecycle: ['events/:1d'],
  scan_limit_reached: false, audit: { s3: { objects: 142, truncated: false, oldest_age_hours: 38 },
    marker_objects_s3: { scanned: 142, unscanned: 0, matches: 6 }, marker_rows_ch: 10, control_rows_ch: 7 } };

test('successful retention alone is insufficient', () => {
  assert.equal(auditPassed(complete, false), true);
  assert.equal(auditPassed(complete, true), false);
  assert.equal(auditPassed(complete), false);
  const largest = structuredClone(complete);
  largest.audit.s3.objects = largest.audit.marker_objects_s3.scanned = 500;
  assert.equal(auditPassed(largest, false), true);
  for (const change of [
    x => { x.audit.s3.objects = 150; x.audit.marker_objects_s3 = { scanned: 143, unscanned: 7, matches: 6 }; },
    x => x.audit.s3.truncated = true, x => x.audit.s3.objects = 141,
    x => x.audit.marker_objects_s3.matches = 143, x => delete x.audit.control_rows_ch,
    x => x.lifecycle.push('other:1d'), x => x.scan_limit_reached = true, x => x.audit_error = '',
    x => x.audit.s3.objects = x.audit.marker_objects_s3.scanned = 501,
  ]) {
    const report = structuredClone(complete);
    change(report);
    assert.equal(auditPassed(report, false), false);
  }
});


test('both pins and a full scan precede the one-shot PATCH, then deliver on that connection', async t => {
  const a = fixture('capture', '1'), b = fixture('manager', '2'), other = fixture('capture', '3');
  t.after(() => [a,b,other].forEach(x => x.local.dispose()));
  const channel = (local, remote) => ({ maxRequest: 4096, maxResponse: 1, timeoutMs: 1000,
    ...podChannel(local.local, local.args.before.metadata.uid, bindPod(local.args), bindPod(remote.args)) });
  let patches = 0, issued = 0, received = 0, gets = 0;
  const item = { Key: 'events/example', Size: 1, ETag: '"a"', LastModified: new Date(1000) };
  const options = {
    now: () => Date.parse('2026-12-19T02:00Z'),
    pin: { uid: 'pin', resourceVersion: '1' },
    patch: async () => {
      patches++;
      return { status: 200, body: { apiVersion: 'v1', kind: 'ConfigMap', immutable: true,
        metadata: { uid: 'pin', resourceVersion: '2', namespace: 'langfuse', name: 'langfuse-events-boxp-1285' },
        data: { state: 'ready', spent: 'true' } } };
    },
    issue: async () => { issued++; return { accessKeyId: 'a', secretAccessKey: 'b', sessionToken: 'c' }; },
    sdk: {
      ListObjectsV2Command: class {}, GetObjectCommand: class {},
      S3Client: class {
        send(command) {
          if (command instanceof options.sdk.GetObjectCommand) gets++;
          return command instanceof options.sdk.ListObjectsV2Command ? { Contents: [item], IsTruncated: false } :
            { ...item, ContentLength: 1, Metadata: {}, ContentType: 'application/json', Body: [Buffer.of(1)] };
        }
        destroy() {}
      },
    },
  };
  const server = await listenChannel({ ...channel(b,a), signalReady: true }, async data => {
    received++;
    return Buffer.of(data.length > 4 ? 1 : 0);
  });
  t.after(() => server.close());
  const run = (client, report) => sendAudited(channel(client,b), server.port, report, false, options);
  await assert.rejects(run(a, complete));
  const { auditRow } = await import('../../../scripts/incident/langfuse-events.mjs');
  const response = { ...item, ContentLength: 1, Metadata: {}, ContentType: 'application/json' };
  const row = auditRow(item, response);
  row.update(Buffer.of(1));
  options.auditRows = [row.finish()];
  await assert.rejects(run(a, complete)); // 142 reported, only one witnessed
  const report = structuredClone(complete);
  report.audit.s3.objects = report.audit.marker_objects_s3.scanned = report.audit.marker_objects_s3.matches = 1;
  await assert.rejects(run(other, report));
  await assert.rejects(run(a, { ...report, scan_limit_reached: true }));
  assert.deepEqual([patches, issued, received], [0,0,0]);
  const [original] = options.auditRows;
  // Independent synthetic permits, never retries of a live capture.
  for (const change of [{ Key: 'events/replaced' }, { ETag: '"b"' }, { Size: 2 }, { LastModified: 1001 }]) {
    options.auditRows = [{ ...original, ...change }];
    await assert.rejects(run(a, report));
  }
  assert.deepEqual([gets, received], [0,0]);
  for (const change of [{ sha256: '0'.repeat(64) }, { Metadata: { id: 'new' } }, { ContentType: 'text/plain' }]) {
    options.auditRows = [{ ...original, ...change }];
    await assert.rejects(run(a, report));
  }
  assert.deepEqual([gets, received], [3,0]);
  options.auditRows = [original];
  await run(a, report);
  assert.deepEqual([patches, issued, gets, received], [8,8,4,1]);
});

test('isolated publisher copies only a canonical public record to the termination file', async t => {
  const { spawnSync } = await import('node:child_process');
  const { mkdirSync, mkdtempSync, writeFileSync, readFileSync, rmSync } = await import('node:fs');
  const { tmpdir } = await import('node:os');
  const { fileURLToPath } = await import('node:url');
  const dir = mkdtempSync(tmpdir() + '/public-');
  mkdirSync(dir + '/input');
  const a = fixture('capture', '1');
  t.after(() => { a.local.dispose(); rmSync(dir, { recursive: true }); });
  const script = fileURLToPath(new URL('../../../argoproj/langfuse/files/langfuse-public.mjs', import.meta.url));
  const line = a.args.observed[0];
  for (const input of [line + 'extra', 'x'.repeat(4096), line]) {
    writeFileSync(dir + '/input/public', input);
    writeFileSync(dir + '/termination', '');
    const child = spawnSync(process.execPath, [script], { cwd: dir, timeout: 2000,
      env: { POD_UID: a.args.before.metadata.uid, ROLE: 'capture' } });
    assert.equal(child.status, input === line ? 0 : 1);
    assert.equal(child.stdout.length + child.stderr.length, 0);
    assert.equal(readFileSync(dir + '/termination', 'utf8'), input === line ? line : '');
  }
});

test('one projected revision binds all five roles before any channel opens', async t => {
  const { packPublic, projectedPeers } = await import('../../../scripts/incident/langfuse-peers.mjs');
  const { mkdtempSync, writeFileSync, renameSync, rmSync } = await import('node:fs');
  const { tmpdir } = await import('node:os');
  const dir = mkdtempSync(tmpdir() + '/peers-'), path = dir + '/public';
  const roles = ['capture', 'manager', 'transfer', 'store', 'restore'];
  const all = roles.map((role, i) => fixture(role, String(i + 1)));
  t.after(() => { all.forEach(x => x.local.dispose()); rmSync(dir, { recursive: true }); });
  const inputs = all.map(x => x.args);
  const lines = inputs.map(x => x.observed[0]);
  const data = packPublic(inputs);
  assert.equal(data, lines.join('\n'));
  const bad = structuredClone(inputs);
  bad[4].after.status.containerStatuses[0].restartCount++;
  assert.throws(() => packPublic(bad));
  const read = (i = 0, deadline = performance.now() + 2000, local = all[i].local) =>
    projectedPeers(path, deadline, roles[i], inputs[i].before.metadata.uid, local);
  await assert.rejects(read());
  writeFileSync(path, '');
  await assert.rejects(read(0, performance.now() + 15));
  writeFileSync(path + '.next', data);
  const pending = read();
  setTimeout(() => renameSync(path + '.next', path), 10);
  const first = await pending;
  await assert.rejects(read(0, performance.now() - 1));
  await assert.rejects(read(0, Infinity));
  await assert.rejects(read(0, 900000));
  await assert.rejects(read(0, performance.now() + 2000, all[1].local));
  const peers = await Promise.all([first, read(1), read(2), read(3), read(4)]);
  for (const [a,b] of [[0,1],[1,2],[1,4],[2,3]]) {
    const limits = { maxRequest: 1, maxResponse: 1, timeoutMs: 1500 };
    const server = await listenChannel({ ...limits, ...peers[b](roles[a]) }, data => data);
    try {
      const client = { ...limits, ...peers[a](roles[b]) };
      assert.deepEqual(await exchange(client, server.port, Buffer.of(1)), Buffer.of(1));
    } finally { await server.close(); }
  }
  assert.throws(() => first('store'));
  for (const invalid of [lines.slice(0,4).join('\n'), [...lines].reverse().join('\n'),
    data + '\n', data.replace(lines[4],
      publicLine('restore', inputs[0].before.metadata.uid, all[4].local.cert)),
    data.replace(lines[1], lines[1].slice(0,-1) + ',"extra":1}'), 'x'.repeat(11000)]) {
    writeFileSync(path, invalid);
    await assert.rejects(read());
  }
});

test('fixed publication rejects substitution, mutable data and ambiguous responses', async t => {
  const { publication, readCapture, packPublic } = await import('../../../scripts/incident/langfuse-peers.mjs');
  const all = ['capture','manager','transfer','store','restore'].map((r,i) => fixture(r,String(i+1)));
  t.after(() => all.forEach(x => x.local.dispose()));
  const inputs = all.map(x => x.args), lines = packPublic(inputs);
  const pin = { uid: '87654321-1234-1234-1234-123456789abc', resourceVersion: '21' };
  const published = { status: 200, body: { apiVersion: 'v1', kind: 'ConfigMap',
    metadata: { namespace: 'codex-drive-backup', name: 'boxp-1285-public-peers',
      uid: pin.uid, resourceVersion: '22' }, immutable: true, data: { ticket: 'BOXP-1285', public: lines } } };
  const receive = (get, deadline = performance.now()+2000) =>
    readCapture(pin, get, deadline, inputs[0].before.metadata.uid, all[0].local);
  const empty = structuredClone(published);
  delete empty.body.data.public;
  delete empty.body.immutable;
  empty.body.metadata.resourceVersion = '21';
  let reads = 0;
  const peer = await receive(async () => ++reads === 1 ? empty : published);
  assert.equal(reads, 2);
  assert.deepEqual(peer('manager').ca, all[1].local.cert);
  await assert.rejects(receive(async () => empty, performance.now()+10));
  await assert.rejects(receive(async () => ({...empty, body:{...empty.body,metadata:published.body.metadata}})));
  for (const change of [
    x => x.status = 403, x => x.body.metadata.uid += '1', x => x.body.metadata.deletionTimestamp = 'now',
    x => x.body.metadata.name += '1', x => x.body.metadata.namespace = 'langfuse',
    x => x.body.data.extra = 'x', x => x.body.immutable = false, x => x.body.binaryData = {x:'AA=='},
    x => x.body.data.public += '\n', x => x.body.metadata.resourceVersion = pin.resourceVersion,
  ]) {
    const bad = structuredClone(published);
    change(bad);
    await assert.rejects(receive(async () => bad));
    await assert.rejects(publication(pin, inputs, async () => bad));
  }
  let calls = 0;
  await assert.rejects(publication(pin, inputs, async () => { calls++; throw Error(); }));
  assert.equal(calls,1);
  inputs[0].observed.length = 0;
  await assert.rejects(publication(pin, inputs, async () => { calls++; }));
  assert.equal(calls,1);
});

test('management waits only for a ticket-only ConfigMap revision', async t => {
  const { mountedPeers, packPublic } = await import('../../../scripts/incident/langfuse-peers.mjs');
  const { mkdtempSync, mkdirSync, writeFileSync, symlinkSync, renameSync, rmSync } = await import('node:fs');
  const { tmpdir } = await import('node:os');
  const dir = mkdtempSync(tmpdir() + '/projection-');
  const all = ['capture','manager','transfer','store','restore'].map((r,i) => fixture(r,String(i+1)));
  t.after(() => { all.forEach(x => x.local.dispose()); rmSync(dir, { recursive: true }); });
  const data = packPublic(all.map(x => x.args));
  const read = () => mountedPeers(dir, performance.now()+2000, 'manager',
    all[1].args.before.metadata.uid, all[1].local);
  for (const rev of ['..old','..new']) {
    mkdirSync(dir+'/'+rev);
    writeFileSync(dir+'/'+rev+'/ticket','BOXP-1285');
  }
  symlinkSync('..old', dir+'/..data');
  symlinkSync('..new', dir+'/next');
  writeFileSync(dir+'/..new/public', data);
  const pending = read();
  setTimeout(() => renameSync(dir+'/next',dir+'/..data'), 30);
  assert.deepEqual((await pending)('capture').ca, all[0].local.cert);
  writeFileSync(dir+'/..new/public','');
  await assert.rejects(read());
  writeFileSync(dir+'/..new/public',data);
  writeFileSync(dir+'/..new/extra','');
  await assert.rejects(read());
});

test('management projection uses the earlier of its deadline and 900 seconds after reading', async t => {
  const { mountedPeers, projectedPeers, readCapture, publishPinned, packPublic } = await import('../../../scripts/incident/langfuse-peers.mjs');
  const { mkdtempSync, mkdirSync, writeFileSync, symlinkSync, rmSync } = await import('node:fs');
  const { tmpdir } = await import('node:os');
  const dir = mkdtempSync(tmpdir() + '/projection-deadline-');
  const roles = ['capture', 'manager', 'transfer', 'store', 'restore'];
  const all = roles.map((role, i) => fixture(role, String(i + 1)));
  t.after(() => { delete performance.now; all.forEach(x => x.local.dispose()); rmSync(dir, { recursive: true }); });
  const data = packPublic(all.map(x => x.args));
  mkdirSync(dir + '/..new');
  writeFileSync(dir + '/..new/ticket', 'BOXP-1285');
  writeFileSync(dir + '/..new/public', data);
  symlinkSync('..new', dir + '/..data');
  let now = 1065476;
  Object.defineProperty(performance, 'now', { configurable: true, value: () => now });
  for (let i = 1; i < roles.length; i++) {
    const target = ['','capture','manager','transfer','manager'][i];
    const receive = deadline => mountedPeers(dir, deadline, roles[i], all[i].args.before.metadata.uid, all[i].local);
    const peer = await receive(21599000);
    assert.ok(peer(target));
    now = 1965475;
    assert.ok(peer(target));
    now = 1965476;
    assert.throws(() => peer(target));
    now = 1065476;
    await assert.rejects(receive(21600000));
  }
  now = 2600000;
  const peer = await mountedPeers(dir, 21599000, 'manager', all[1].args.before.metadata.uid, all[1].local);
  now = 2698999;
  assert.ok(peer('capture'));
  now = 21599000;
  assert.throws(() => peer('capture'));
  now = 1000;
  const uid = all[0].args.before.metadata.uid;
  await assert.rejects(mountedPeers(dir, 21599000, 'capture', uid, all[0].local));
  await assert.rejects(projectedPeers(dir + '/..new/public', 900000, 'manager', all[1].args.before.metadata.uid, all[1].local));
  const pin = { uid: '87654321-1234-1234-1234-123456789abc', resourceVersion: '21' };
  let calls = 0;
  await assert.rejects(readCapture(pin, async () => { calls++; }, 900000, uid, all[0].local));
  await assert.rejects(publishPinned({ pin, uid, localLine: all[0].args.observed[0], digest: '0'.repeat(64),
    deadline: 900000, get: async () => { calls++; }, patch: async () => { calls++; } }));
  assert.equal(calls, 0);
});
