// Synthetic capture process only. The parent supplies disposable MinIO credentials.
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { join } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { fixture, rehearsalIPs as ips } from './pod-fixture.mjs';
import { issueLocal } from './sts-local.mjs';
import { bindPod, podChannel } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { roleLink } from '../../../scripts/incident/langfuse-channel.mjs';
import { localPatch } from '../../../scripts/incident/langfuse-local.mjs';
import { sendAudited } from '../../../scripts/incident/langfuse-audited.mjs';
import { abortMs, maxArchive, maxBody, maxObjects, readMs } from '../../../argoproj/langfuse/files/langfuse-limits.mjs';
import { witnessAudit } from '../../../scripts/incident/langfuse-witness.mjs';

export async function syntheticAudit(sdkRoot) {
  const endpoint = 'http://127.0.0.1:19000', Bucket = 'langfuse';
  const sdk = createRequire(join(sdkRoot, 'package.json'))('@aws-sdk/client-s3');
  const capture = fixture('capture', '1');
  const self = bindPod(capture.args);
  const config = once(process, 'message');
  process.send(capture.args);
  const [{ path, peer, credentials, port, count, pin }] = await config;
  process.disconnect();

  // Only the checked-in audit function runs. ClickHouse and subsequent steps are simulated.
  const source = readFileSync(new URL('../../../argoproj/langfuse/files/retention.mjs', import.meta.url), 'utf8');
  const audit = source.match(/^async function audit\(\) \{[\s\S]*?^\}/m)[0];
  const run = Function('process', 'report', 'chQuery', 'BUCKET', 'AuditClient', 'ListObjectsV2Command',
    'GetObjectCommand', audit + '\nreturn audit()');
  let reads = 0, issued = 0, session, began, cpu;
  class Client extends sdk.S3Client {
    constructor(options) { super({ ...options, maxAttempts: 1 }); }
    send(command, options) {
      if (command instanceof sdk.GetObjectCommand) reads++;
      return super.send(command, options);
    }
  }
  const witness = witnessAudit({ ...sdk, S3Client: Client });
  const report = { retention_days: 30, raw_event_days: 1, lifecycle: ['events/:1d'], scan_limit_reached: false };
  await run({ env: { S3_ENDPOINT: endpoint, MINIO_ROOT_PASSWORD: credentials.secretAccessKey,
    RETENTION_SCAN_OBJECTS: String(maxObjects), RETENTION_SCAN_MIB: String(maxBody / 1024 ** 2),
    SYNTHETIC_MARKER: 'marker', SYNTHETIC_CONTROL_MARKER: 'control' } }, report,
    async () => '{"data":[{"traces":1,"rows":1,"n":1}]}', Bucket, witness.S3Client,
    sdk.ListObjectsV2Command, sdk.GetObjectCommand);
  assert.equal(reads, count);
  assert.equal(report.audit.marker_objects_s3.unscanned, 0);
  const auditMs = Math.round(performance.now());
  try {
    await sendAudited({ link: roleLink('capture', 'manager', ips),
      ...podChannel(capture.local, self.uid, self, peer),
      maxRequest: maxArchive, maxResponse: 1, timeoutMs: 180000 }, port, report, false, {
      now: () => Date.parse('2026-12-19T02:00Z'),
      auditRows: witness.rows(), sdk, pin, patch: localPatch({ path, deadline: performance.now() + 10000 }),
      issue: async (now, policy, signal) => {
        issued++;
        began = now;
        cpu = process.cpuUsage();
        session = await issueLocal(credentials, now, policy, signal);
        return session;
      },
    });
  } finally { capture.local.dispose(); }
  assert.equal(issued, 1);
  const { user, system } = process.cpuUsage(cpu);
  const maxRSSKiB = process.resourceUsage().maxRSS;
  console.log({ reads, issued, auditMs, throughAckMs: Date.now() - began,
    throughAckCpuMs: Math.round((user + system) / 1000), maxRSSKiB });
  assert.ok(maxRSSKiB < 256 * 1024);
  const limited = new sdk.S3Client({ credentials: session, endpoint, region: 'us-east-1',
    forcePathStyle: true, maxAttempts: 1 });
  const denied = command => assert.rejects(limited.send(command, { abortSignal: AbortSignal.timeout(2000) }),
    e => e.$metadata?.httpStatusCode === 403);
  const list = Prefix => new sdk.ListObjectsV2Command({ Bucket, Prefix });
  try {
    await denied(list('other'));
    await denied(new sdk.GetObjectCommand({ Bucket, Key: 'other' }));
    await denied(new sdk.PutObjectCommand({ Bucket, Key: 'events/forbidden', Body: 'fixture' }));
    assert.ok(Date.now() < began + abortMs);
    await limited.send(list('events/'), { abortSignal: AbortSignal.timeout(1000) });
    await sleep(began + readMs + 2000 - Date.now());
    await denied(list('events/'));
    await denied(new sdk.HeadObjectCommand({ Bucket, Key: 'events/1' }));
  } finally { limited.destroy(); }
}
