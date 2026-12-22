import assert from 'node:assert/strict';
import { once } from 'node:events';
import { syntheticCapture } from './synthetic-capture.mjs';
import { supervisedProbe } from '../../../scripts/incident/langfuse-supervised-probe.mjs';
// Synthetic data only. Run in a fresh network namespace with only lo up.
import test from 'node:test';
import { createServer } from 'node:net';
import { assertQuiescent } from '../../../scripts/incident/langfuse-quiescent.mjs';
import { networkInterfaces } from 'node:os';
import { join } from 'node:path';
import { maxBody } from '../../../argoproj/langfuse/files/langfuse-limits.mjs';
const { MINIO_TEST_BINARY: minio, RESTIC_TEST_BINARY: binary, RESTIC_TEST_TMPDIR: root } = process.env;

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
    syntheticCapture(root, binary));
});

test('fixed MinIO: the largest accepted generation at about 200m', { skip: process.env.MINIO_TEST_FULL !== '1' }, async () => {
  assert.deepEqual(Object.keys(networkInterfaces()), ['lo']);
  await supervisedProbe(root, minio, join(root, 'package.json'), false,
    syntheticCapture(root, binary, false, { puts: 13, slow: true }), maxBody / (256 * 1024));
});
