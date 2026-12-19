import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:net';
import { once } from 'node:events';
import { assertNoTCP } from '../../../scripts/incident/langfuse-quiescent.mjs';

test('the pod rehearsal refuses a live listener even on loopback', async () => {
  const server = createServer().listen(0, '127.0.0.1');
  await once(server, 'listening');
  try { assert.throws(assertNoTCP, /network not quiescent/); }
  finally { server.close(); await once(server, 'close'); }
});
