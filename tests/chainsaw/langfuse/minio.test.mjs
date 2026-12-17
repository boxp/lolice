// Synthetic data only. Run in a fresh network namespace with only lo up.
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomBytes, createHash } from 'node:crypto';
import { once } from 'node:events';
import { mkdtempSync, cpSync, rmSync, writeFileSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { networkInterfaces } from 'node:os';
import { join } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { captureEvents, restoreEvents, compareEvents, decodeEvents } from '../../../scripts/incident/langfuse-events.mjs';
import { saveRestic, readRestic } from '../../../scripts/incident/langfuse-restic.mjs';

const { MINIO_TEST_BINARY: minio, RESTIC_TEST_BINARY: binary, RESTIC_TEST_TMPDIR: root } = process.env;
const Bucket = 'langfuse', endpoint = 'http://127.0.0.1:19000';

test('fixed MinIO: capture, independent restic, conditional restore, restart', { skip: !minio }, async () => {
  assert.deepEqual(Object.keys(networkInterfaces()), ['lo']);
  assert.equal(createHash('sha256').update(readFileSync(minio)).digest('hex'),
    'c7bc8ac0086156c86d46618f1b4766f5e0c81d933f0ecbab68598e5d3577e763');
  const sdk = createRequire(join(root, 'package.json'))('@aws-sdk/client-s3');
  const dir = mkdtempSync(join(root, 'minio-test-'));
  const credentials = { accessKeyId: 'synthetic', secretAccessKey: randomBytes(24).toString('hex') };
  let server, client;
  async function start(volume) {
    server = spawn(minio, ['server', '--address', '127.0.0.1:19000', join(dir, volume)], {
      stdio: 'ignore', cwd: dir, env: { HOME: dir, TMPDIR: dir, MINIO_BROWSER: 'off',
        MINIO_ROOT_USER: credentials.accessKeyId, MINIO_ROOT_PASSWORD: credentials.secretAccessKey },
    });
    for (let i = 0; i < 100; i++) {
      assert.equal(server.exitCode, null);
      const ready = await fetch(endpoint + '/minio/health/ready', {
        redirect: 'error', signal: AbortSignal.timeout(500),
      }).catch(() => null);
      if (ready?.ok) break;
      assert.ok(i < 99, 'MinIO did not become ready');
      await sleep(100);
    }
    client = new sdk.S3Client({ endpoint, credentials, region: 'us-east-1', forcePathStyle: true, maxAttempts: 1 });
    const send = command => client.send(command, { abortSignal: AbortSignal.timeout(5000) });
    return {
      expireEvents: () => send(new sdk.PutBucketLifecycleConfigurationCommand({
        Bucket, LifecycleConfiguration: { Rules: [{
          ID: 'expire-events', Status: 'Enabled', Filter: { Prefix: 'events/' }, Expiration: { Days: 1 },
        }] },
      })),
      lifecycle: () => send(new sdk.GetBucketLifecycleConfigurationCommand({ Bucket })),
      create: () => send(new sdk.CreateBucketCommand({ Bucket })),
      list: input => send(new sdk.ListObjectsV2Command({ ...input, MaxKeys: 50 })),
      get: input => send(new sdk.GetObjectCommand(input)),
      put: input => send(new sdk.PutObjectCommand(input)),
    };
  }
  async function stop() {
    client?.destroy();
    if (server?.pid && server.exitCode === null && !server.signalCode) {
      const ended = once(server, 'exit');
      server.kill();
      const timer = setTimeout(() => server.kill('SIGKILL'), 10000);
      try { assert.deepEqual(await ended, [0, null]); } finally { clearTimeout(timer); }
    }
  }
  try {
    const src = await start('source');
    await src.create();
    const count = 127;
    for (let i = 0; i < count; i++)
      await src.put({ Bucket, Key: 'events/' + i, Body: randomBytes(256 * 1024),
        Metadata: { id: String(i) }, ContentType: 'application/json' });
    await src.put({ Bucket, Key: 'other', Body: 'excluded' });
    const data = await captureEvents(src);
    assert.equal(decodeEvents(data).length, count);
    await src.put({ Bucket, Key: 'events/compressed', Body: 'fixture', ContentEncoding: 'gzip' });
    await assert.rejects(captureEvents(src), /^Error: event capture failed$/);
    await stop();
    rmSync(join(dir, 'source'), { recursive: true });
    const repository = join(dir, 'local'), passwordFile = join(dir, 'synthetic');
    writeFileSync(passwordFile, randomBytes(32).toString('hex'), { mode: 0o600 });
    const verification = saveRestic(data, { repository, passwordFile, binary });
    data.fill(0);
    const received = join(dir, 'received');
    cpSync(repository, received, { recursive: true });
    rmSync(repository, { recursive: true });
    const payload = readRestic({ ...verification, binary, passwordFile, repository: received });
    const dst = await start('target');
    await dst.create();
    await dst.expireEvents();
    await restoreEvents(payload, dst);
    await assert.rejects(dst.put({ Bucket, Key: 'events/0', Body: 'collision', IfNoneMatch: '*' }),
      error => error.$metadata?.httpStatusCode === 412);
    await compareEvents(payload, dst);
    await stop();
    const restarted = await start('target');
    await compareEvents(payload, restarted);
    const { Rules } = await restarted.lifecycle();
    assert.equal(Rules.length, 1);
    assert.equal(Rules[0].Status, 'Enabled');
    assert.equal(Rules[0].Filter.Prefix, 'events/');
    assert.equal(Rules[0].Expiration.Days, 1);
    payload.fill(0);
  } finally {
    try { await stop(); } finally { rmSync(dir, { recursive: true, force: true }); }
  }
});
