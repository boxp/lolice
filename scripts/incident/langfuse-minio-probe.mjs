import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomBytes, createHash } from 'node:crypto';
import { once } from 'node:events';
import { mkdtempSync, rmSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { join } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { restoreEvents, compareEvents, decodeEvents } from './langfuse-events.mjs';
import { expiryBaseline, compareExpiry, monitorScans, observationEnd, observeExpiry } from './langfuse-expiry.mjs';
import { maxObjects } from '../../argoproj/langfuse/files/langfuse-limits.mjs';
const Bucket = 'langfuse', endpoint = 'http://127.0.0.1:19000';


// Synthetic fixtures only. The server and SDK are restricted to loopback.
async function withServer(root, minio, sdkPath, run) {
  assert.equal(createHash('sha256').update(readFileSync(minio)).digest('hex'),
    'e4b0a1df27ffead76ec3cff44236a3cdef93bb22af4191e47d4683476ff2791d');
  const sdk = createRequire(sdkPath)('@aws-sdk/client-s3');
  const dir = mkdtempSync(join(root, 'minio-test-'));
  const credentials = { accessKeyId: 'minio', secretAccessKey: randomBytes(24).toString('hex') };
  let server, client;
  async function start(volume) {
    server = spawn(minio, ['server', '--address', '127.0.0.1:19000', join(dir, volume)], {
      stdio: 'ignore', cwd: dir, env: { HOME: dir, TMPDIR: dir, MINIO_BROWSER: 'off',
        // Bind only to loopback in the isolated synthetic environment.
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
      all: () => send(new sdk.ListObjectsV2Command({ Bucket, MaxKeys: maxObjects + 1 })),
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
    return await run({ start, stop, dir, credentials });
  } finally {
    try { await stop(); } finally { rmSync(dir, { recursive: true, force: true }); }
  }
}

export async function probe(root, minio, sdkPath, long, acquire, deliver, count = 127) {
  let data;
  const acquired = Date.now();
  if (long) observationEnd(acquired, (Math.floor(acquired / 86400000) + 2) * 86400000);
  try {
    await withServer(root, minio, sdkPath, async ({ start, dir, credentials }) => {
      const src = await start('source');
      await src.create();
      data = await acquire({ src, count, dir, credentials });
    });
    // The source has stopped and its entire working directory is gone.
    await deliver(data, acquired);
  } finally { data?.fill(0); }
}

export async function restoreProbe(root, minio, sdkPath, long, payload, acquired) {
  await withServer(root, minio, sdkPath, async ({ start, stop }) => {
    const dst = await start('target');
    await dst.create();
    await dst.expireEvents();
    await restoreEvents(payload, dst);
    const keys = new Set(decodeEvents(payload).map(row => row.Key));
    await assert.rejects(dst.put({ Bucket, Key: keys.values().next().value, Body: 'collision', IfNoneMatch: '*' }),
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
    if (long) {
      observationEnd(acquired, initial.deadline);
      const origin = performance.now(), wall = Date.now();
      function remaining() {
        assert.ok(Math.abs(Date.now() - wall - (performance.now() - origin)) < 1000);
        return initial.deadline - Date.now();
      }
      let samples = 0;
      await monitorScans(async () => {
        const counters = await sample();
        if (samples++ % 10 === 0) console.log({ stage: 'hour', samples, ...counters });
        return counters;
      });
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
  });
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
