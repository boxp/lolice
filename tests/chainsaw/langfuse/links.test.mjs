import test from 'node:test';
import assert from 'node:assert/strict';
import { fixture } from './pod-fixture.mjs';
import { bindPod, podChannel } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { roleLink, listenChannel, exchange, exchangeWhenReady } from '../../../scripts/incident/langfuse-channel.mjs';

const ips = { capture: '127.0.0.2', manager: '127.0.0.3', transfer: '127.0.0.4',
  restore: '127.0.0.5', store: '127.0.0.6' };
test('reject unreviewable destinations and reverse or absent routes', () => {
  for (const manager of [undefined, 'localhost', '0.0.0.0', '::1', ips.capture, '8.8.8.8', '192.178.1.1'])
    assert.throws(() => roleLink('capture', 'manager', { ...ips, manager }));
  for (const role of ['capture', 'restore', 'store', 'transfer', 'constructor'])
    assert.throws(() => roleLink('capture', role, ips));
  assert.throws(() => roleLink('manager', 'capture', ips));
});

test('five independent identities on the four fixed ports', async () => {
  const roles = Object.keys(ips);
  const pods = Object.fromEntries(roles.map((role, i) => [role, fixture(role, String(i+1))]));
  const options = (a, b, link) => {
    const self = bindPod(pods[a].args);
    return { ...podChannel(pods[a].local, self.uid, self, bindPod(pods[b].args)),
      link, maxRequest: 2, maxResponse: 1, timeoutMs: 2000 };
  };
  try {
    for (const [a,b,port] of [['capture','manager',8443],['manager','transfer',8444],
      ['manager','restore',8445],['transfer','store',8446]]) {
      const link = roleLink(a,b,ips);
      const client = options(a,b,link);
      await assert.rejects(listenChannel(client, async () => Buffer.of(1)));
      assert.equal(link.source, ips[a]);
      assert.equal(link.host, ips[b]);
      let calls = 0;
      const server = await listenChannel({ ...options(b,a,link), signalReady: a === 'capture' },
        async data => { calls++; assert.deepEqual(data, Buffer.of(9)); return Buffer.of(1); });
      try {
        assert.equal(server.port, port);
        await assert.rejects(exchange(client, port+1, Buffer.of(9)));
        await assert.rejects(exchange({ ...client, link: { ...link, host: '0.0.0.0' } }, port, Buffer.of(9)));
        const result = a === 'capture' ? await exchangeWhenReady(client, port, () => Buffer.of(9))
          : await exchange(client, port, Buffer.of(9));
        assert.deepEqual(result, Buffer.of(1));
        assert.equal(calls, 1);
      } finally { await server.close(); }
    }
  } finally { for (const p of Object.values(pods)) p.local.dispose(); }
});
