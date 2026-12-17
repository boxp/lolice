// Synthetic data only. Run in a fresh network namespace with only lo up.
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn, fork } from 'node:child_process';
import { randomBytes, createHash } from 'node:crypto';
import { once } from 'node:events';
import { mkdtempSync, cpSync, rmSync, writeFileSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { networkInterfaces } from 'node:os';
import { join } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { captureEvents, restoreEvents, compareEvents, decodeEvents } from '../../../scripts/incident/langfuse-events.mjs';
import { expiryBaseline, compareExpiry, monitorScans, observationEnd, observeExpiry } from '../../../scripts/incident/langfuse-expiry.mjs';
import { saveRestic, readRestic } from '../../../scripts/incident/langfuse-restic.mjs';

const { MINIO_TEST_BINARY: minio, RESTIC_TEST_BINARY: binary, RESTIC_TEST_TMPDIR: root } = process.env;
const Bucket = 'langfuse', endpoint = 'http://127.0.0.1:19000';

import { servePermit } from '../../../scripts/incident/langfuse-local.mjs';
import { listenChannel } from '../../../scripts/incident/langfuse-channel.mjs';
import { fixture } from './pod-fixture.mjs';
import { bindPod, podChannel } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';

test('fixed MinIO: single STS capture, expiry, independent restic, conditional restore, restart', { skip: !minio }, async () => {
  assert.deepEqual(Object.keys(networkInterfaces()), ['lo']);
  assert.equal(createHash('sha256').update(readFileSync(minio)).digest('hex'),
    'c7bc8ac0086156c86d46618f1b4766f5e0c81d933f0ecbab68598e5d3577e763');
  const sdk = createRequire(join(root, 'package.json'))('@aws-sdk/client-s3');
  const dir = mkdtempSync(join(root, 'minio-test-'));
  const credentials = { accessKeyId: 'minio', secretAccessKey: randomBytes(24).toString('hex') };
  let server, client;
  async function start(volume) {
    server = spawn(minio, ['server', '--address', '127.0.0.1:19000', join(dir, volume)], {
      stdio: 'ignore', cwd: dir, env: { HOME: dir, TMPDIR: dir, MINIO_BROWSER: 'off',
        // This server is loopback-only in a fresh, synthetic network namespace.
        MINIO_PROMETHEUS_AUTH_TYPE: 'public', MINIO_SCANNER_CYCLE: '2s',
        MINIO_ROOT_USER: credentials.accessKeyId, MINIO_ROOT_PASSWORD: credentials.secretAccessKey },
    });
    client = new sdk.S3Client({ endpoint, credentials, region: 'us-east-1', forcePathStyle: true, maxAttempts: 1 });
    const send = command => client.send(command, { abortSignal: AbortSignal.timeout(5000) });
    for (let i = 0; i < 100; i++) {
      assert.equal(server.exitCode, null);
      const ready = await fetch(endpoint + '/minio/health/ready', {
        redirect: 'error', signal: AbortSignal.timeout(500),
      }).catch(() => null);
      // Only the synthetic server's bootstrap is polled. Its health
      // endpoint can succeed before the S3 layer has initialized.
      if (ready?.ok) {
        try {
          await send(new sdk.ListBucketsCommand({}));
          break;
        } catch (error) {
          if (error.name !== 'XMinioServerNotInitialized') throw error;
        }
      }
      assert.ok(i < 99, 'MinIO did not become ready');
      await sleep(100);
    }
    return {
      expireEvents: () => send(new sdk.PutBucketLifecycleConfigurationCommand({
        Bucket, LifecycleConfiguration: { Rules: [{
          ID: 'expire-events', Status: 'Enabled', Filter: { Prefix: 'events/' }, Expiration: { Days: 1 },
        }] },
      })),
      lifecycle: () => send(new sdk.GetBucketLifecycleConfigurationCommand({ Bucket })),
      all: () => send(new sdk.ListObjectsV2Command({ Bucket, MaxKeys: 201 })),
      head: input => send(new sdk.HeadObjectCommand(input)),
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
    const hashes = new Map();
    for (let i = 0; i < count; i++) {
      const Body = randomBytes(256 * 1024);
      hashes.set('events/' + i, createHash('sha256').update(Body).digest('hex'));
      await src.put({ Bucket, Key: 'events/' + i, Body,
        Metadata: { id: String(i) }, ContentType: 'application/json' });
    }
    await src.put({ Bucket, Key: 'other', Body: 'excluded' });
    const acquired = Date.now();
    if (process.env.MINIO_TEST_LONG === '1') {
      // Refuse before capture if even a same-day restore cannot fit.
      observationEnd(acquired, (Math.floor(acquired / 86400000) + 2) * 86400000);
    }
    const data = await admittedCapture({ hashes, count, dir, credentials });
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
    await scanProgress('restored');
    await stop();
    const restarted = await start('target');
    await compareEvents(payload, restarted);
    const { Rules } = await restarted.lifecycle();
    assert.equal(Rules.length, 1);
    assert.equal(Rules[0].Status, 'Enabled');
    assert.equal(Rules[0].Filter.Prefix, 'events/');
    assert.equal(Rules[0].Expiration.Days, 1);
    const keys = new Set(decodeEvents(payload).map(row => row.Key));
    payload.fill(0);
    const control = randomBytes(32);
    await restarted.put({ Bucket, Key: 'control', IfNoneMatch: '*', Body: control });
    await scanProgress('restarted');
    const initial = await expiryBaseline(await restarted.all(), keys, restarted.head);
    assert.ok(Date.now() < initial.deadline);
    compareExpiry(initial, await restarted.all(), Date.now());
    const verifyControl = async () => {
      const result = await restarted.get({ Bucket, Key: 'control', IfMatch: initial.rows.get('control').ETag });
      return Buffer.from(await result.Body.transformToByteArray()).equals(control);
    };
    assert.ok(await verifyControl());
    if (process.env.MINIO_TEST_LONG === '1') {
      observationEnd(acquired, initial.deadline);
      const origin = performance.now(), wall = Date.now();
      function remaining() {
        assert.ok(Math.abs(Date.now() - wall - (performance.now() - origin)) < 1000);
        return initial.deadline - Date.now();
      }
      await monitorScans(sample);
      console.log('restarted scanner: one hour verified');
      while (remaining() > 60000) {
        await sleep(Math.min(60000, Math.max(1, remaining() - 30000)));
        if (remaining() > 60000) {
          const page = await restarted.all();
          assert.ok(remaining() > 0);
          compareExpiry(initial, page, Date.now());
        }
      }
      await observeExpiry(initial, { acquired, list: restarted.all, verifyControl });
      console.log('post-expiry list and control verified');
    }
  } finally {
    try { await stop(); } finally { rmSync(dir, { recursive: true, force: true }); }
  }
});

async function admittedCapture({ hashes, count, dir, credentials }) {
  const pin = { uid: 'fixture', resourceVersion: '10' };
  const manager = fixture('manager', '2');
  const self = bindPod(manager.args);
  let patches = 0, deliveries = 0, server, permit, data, child;
  try {
    const path = '\0' + randomBytes(20).toString('hex');
    permit = await servePermit({ path, pin, deadline: performance.now() + 90000, patch: async () => {
      patches++;
      return { status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1',
        metadata: { name: 'langfuse-events-boxp-1285', namespace: 'langfuse', uid: pin.uid, resourceVersion: '11' },
        immutable: true, data: { state: 'spent' } } };
    } });
    child = fork(new URL('./audit-minio.mjs', import.meta.url), [], {
      cwd: dir, env: { RESTIC_TEST_TMPDIR: root }, timeout: 100000,
    });
    const exited = once(child, 'exit');
    const [capture] = await Promise.race([once(child, 'message'), exited.then(() => [])]);
    assert.ok(capture, 'capture must publish its identity');
    server = await listenChannel({
      ...podChannel(manager.local, self.uid, self, capture),
      maxRequest: 34 * 1024 ** 2, maxResponse: 1, timeoutMs: 30000, signalReady: true,
    }, async payload => {
      deliveries++;
      data = payload;
      return Buffer.of(1);
    });
    child.send({ path, credentials, peer: self, port: server.port, count, pin });
    assert.deepEqual(await exited, [0, null]);
    assert.deepEqual([patches, deliveries], [1, 1]);
    const rows = decodeEvents(data);
    assert.equal(rows.length, count);
    for (const { Key, Body, Metadata, ContentType } of rows) {
      assert.equal(createHash('sha256').update(Body).digest('hex'), hashes.get(Key));
      assert.equal(ContentType, 'application/json');
      assert.deepEqual(Metadata, { id: Key.slice('events/'.length) });
      hashes.delete(Key);
    }
    assert.equal(hashes.size, 0);
    return data;
  } catch (error) {
    data?.fill(0);
    throw error;
  } finally {
    if (child && child.exitCode === null && !child.signalCode) child.kill();
    await server?.close();
    await permit?.close();
    manager.local.dispose();
  }
}

async function sample() {
  const res = await fetch(endpoint + '/minio/v2/metrics/cluster', {
    redirect: 'error', signal: AbortSignal.timeout(5000),
  });
  assert.equal(res.status, 200);
  const lines = (await res.text()).split('\n');
  function counter(name) {
    const values = lines.filter(line => line.startsWith('minio_node_scanner_' + name + '{'));
    assert.equal(values.length, 1);
    const value = Number(values[0].split(' ').at(-1));
    assert.ok(Number.isSafeInteger(value) && value >= 0);
    return value;
  }
  return { finished: counter('bucket_scans_finished'), objects: counter('objects_scanned') };
}

async function scanProgress(stage) {
  const first = await sample();
  console.log({ stage, first });
  const until = performance.now() + 90000;
  while (performance.now() < until) {
    await sleep(2000);
    const next = await sample();
    if (next.finished > first.finished) console.log({ stage, next });
    if (next.finished > first.finished && next.objects > first.objects) {
      return;
    }
  }
  assert.fail('no scanner progress');
}
