import { probe } from '../../../scripts/incident/langfuse-minio-probe.mjs';
// Synthetic data only. Run in a fresh network namespace with only lo up.
import test from 'node:test';
import assert from 'node:assert/strict';
import { fork } from 'node:child_process';
import { randomBytes, createHash } from 'node:crypto';
import { once } from 'node:events';
import { cpSync, rmSync, writeFileSync } from 'node:fs';
import { networkInterfaces } from 'node:os';
import { join } from 'node:path';
import { captureEvents, decodeEvents } from '../../../scripts/incident/langfuse-events.mjs';
import { saveRestic, readRestic } from '../../../scripts/incident/langfuse-restic.mjs';

const { MINIO_TEST_BINARY: minio, RESTIC_TEST_BINARY: binary, RESTIC_TEST_TMPDIR: root } = process.env;
const Bucket = 'langfuse';

import { servePermit } from '../../../scripts/incident/langfuse-local.mjs';
import { listenChannel } from '../../../scripts/incident/langfuse-channel.mjs';
import { fixture } from './pod-fixture.mjs';
import { bindPod, podChannel } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';

test('fixed MinIO: single STS capture, expiry, independent restic, conditional restore, restart', { skip: !minio }, async () => {
  assert.deepEqual(Object.keys(networkInterfaces()), ['lo']);
  await probe(root, minio, join(root, 'package.json'), process.env.MINIO_TEST_LONG === '1',
    async ({ src, count, dir, credentials }) => {
      const hashes = new Map();
      for (let i = 0; i < count; i++) {
        const Body = randomBytes(256 * 1024);
        hashes.set('events/' + i, createHash('sha256').update(Body).digest('hex'));
        await src.put({ Bucket, Key: 'events/' + i, Body,
          Metadata: { id: String(i) }, ContentType: 'application/json' });
      }
      await src.put({ Bucket, Key: 'other', Body: 'excluded' });
      const data = await admittedCapture({ hashes, count, dir, credentials });
      await src.put({ Bucket, Key: 'events/compressed', Body: 'fixture', ContentEncoding: 'gzip' });
      await assert.rejects(captureEvents(src), /^Error: event capture failed$/);
      return data;
    }, (data, dir) => {
      const repository = join(dir, 'local'), passwordFile = join(dir, 'synthetic');
      writeFileSync(passwordFile, randomBytes(32).toString('hex'), { mode: 0o600 });
      const verification = saveRestic(data, { repository, passwordFile, binary });
      data.fill(0);
      const received = join(dir, 'received');
      cpSync(repository, received, { recursive: true });
      rmSync(repository, { recursive: true });
      return readRestic({ ...verification, binary, passwordFile, repository: received });
    });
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
