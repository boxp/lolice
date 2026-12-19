// Only launched by publisher-api in a private network. No API credentials.
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { networkInterfaces } from 'node:os';
import { runRole } from '../../../scripts/incident/langfuse-startup.mjs';
import { exchangeWhenReady, listenChannel, roleLink } from '../../../scripts/incident/langfuse-channel.mjs';
import { consumeOnce } from '../../../scripts/incident/langfuse-once.mjs';
import { localPatch } from '../../../scripts/incident/langfuse-local.mjs';

assert.deepEqual(Object.keys(networkInterfaces()).sort(), ['lo','lo:1','lo:2','lo:3','lo:4','lo:5']);
const role = process.argv[2];
const deadline = performance.now() + 25000;
const receive = async expected => assert.deepEqual(await once(process,'message'), [expected, undefined]);
const clients = { manager: 'capture', transfer: 'manager', restore: 'manager', store: 'transfer' };
const limits = { maxRequest: 1, maxResponse: 1, timeoutMs: 8000, signalReady: true };
let key;
await runRole({ role, env: process.env, deadline,
  directory: role === 'capture' ? '.' : 'manager-volume',
  async publish(line) {
    process.send(line);
    await receive('projected');
  },
  async run({ peer, ips }) {
    async function forward(to) {
      const link = roleLink(role, to, ips);
      const tls = peer(to);
      key = tls.key;
      const result = await exchangeWhenReady({ ...limits, ...tls, link }, link.port, async () => {
        if (role === 'capture') {
          await consumeOnce(JSON.parse(process.argv[3]), localPatch({ path: 'permit.sock', deadline }), 'capture');
        }
        return Buffer.of(1);
      });
      assert.deepEqual(result, Buffer.of(1));
    }
    if (role === 'capture') return forward('manager');
    const from = clients[role];
    const tls = peer(from);
    key = tls.key;
    let count = 0;
    const server = await listenChannel({ ...limits, ...tls, link: roleLink(from, role, ips) },
      async data => {
        assert.equal(++count, 1);
        assert.deepEqual(data, Buffer.of(1));
        if (role === 'transfer') await forward('store');
        if (role === 'manager') {
          await forward('transfer');
          await forward('restore');
        }
        return Buffer.of(1);
      });
    try {
      process.send('listening');
      await receive('stop');
      assert.equal(count, 1);
      assert.equal(server.closed, false);
    } finally { await server.close(); }
  },
});
assert.ok(key?.length && key.every(b => b === 0));
process.disconnect();
