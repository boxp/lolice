import { supervisedProbe } from '../../../scripts/incident/langfuse-supervised-probe.mjs';
// Synthetic data only. Run in a fresh network namespace with only lo up.
import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:net';
import { assertQuiescent } from '../../../scripts/incident/langfuse-quiescent.mjs';
import { fork } from 'node:child_process';
import { randomBytes, createHash } from 'node:crypto';
import { once } from 'node:events';
import { mockRoundtrip } from './mock-roundtrip.mjs';
import { networkInterfaces } from 'node:os';
import { join } from 'node:path';
import { captureEvents, decodeEvents } from '../../../scripts/incident/langfuse-events.mjs';


const { MINIO_TEST_BINARY: minio, RESTIC_TEST_BINARY: binary, RESTIC_TEST_TMPDIR: root } = process.env;
const Bucket = 'langfuse';

import { servePermit } from '../../../scripts/incident/langfuse-local.mjs';
import { fixture } from './pod-fixture.mjs';
import { bindPod } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';


test('a leftover listener blocks the isolated rehearsal', { skip: !process.env.MINIO_TEST_BINARY }, async () => {
  assert.deepEqual(Object.keys(networkInterfaces()), ['lo']);
  assertQuiescent();
  const server = createServer().listen(0, '127.0.0.1');
  await once(server, 'listening');
  try { assert.throws(assertQuiescent); }
  finally { server.close(); await once(server, 'close'); }
  assertQuiescent();
});

test('fixed MinIO: single STS capture, expiry, independent restic via mock Drive, conditional restore, restart', { skip: !minio }, async () => {
  assert.deepEqual(Object.keys(networkInterfaces()), ['lo']);
  await supervisedProbe(root, minio, join(root, 'package.json'), process.env.MINIO_TEST_LONG === '1',
    async ({ src, count, dir, credentials }) => {
      const hashes = new Map();
      let sample;
      for (let i = 1; i <= count; i++) {
        const Body = randomBytes(256 * 1024);
        if (i === 1) sample = Buffer.from(Body.subarray(0, 64));
        hashes.set('events/' + i, createHash('sha256').update(Body).digest('hex'));
        await src.put({ Bucket, Key: 'events/' + i, Body,
          Metadata: { id: String(i) }, ContentType: 'application/json' });
      }
      await src.put({ Bucket, Key: 'other', Body: 'excluded' });
      const data = await admittedCapture({ hashes, sample, count, dir, credentials });
      await src.put({ Bucket, Key: 'events/compressed', Body: 'fixture', ContentEncoding: 'gzip' });
      await assert.rejects(captureEvents(src), /^Error: event capture failed$/);
      return data;
    });
});

async function admittedCapture({ hashes, sample, count, dir, credentials }) {
  const pin = { uid: 'fixture', resourceVersion: '10' };
  const manager = fixture('manager', '2');
  const self = bindPod(manager.args);
  let patches = 0, deliveries = 0, permit, data, child;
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
    await mockRoundtrip(null, { binary, root: dir, external: {
      capture, manager, sample,
      async send(port) {
        child.send({ path, credentials, peer: self, port, count, pin });
        assert.deepEqual(await exited, [0, null]);
      },
    }, onRestore: async payload => {
      deliveries++;
      data = Buffer.from(payload);
    } });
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
    await permit?.close();
    manager.local.dispose();
  }
}
