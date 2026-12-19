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

test('bind each public record to its stable unique Pod IPv4', async () => {
  const { bindAddresses } = await import('../../../scripts/incident/langfuse-addresses.mjs');
  const pods = Object.keys(ips).map((role, i) => fixture(role, String(i+1)));
  try {
    const args = pods.map(p => p.args);
    for (const { before, after, role } of args) for (const pod of [before, after]) {
      pod.status.podIP = ips[role];
      pod.status.podIPs = [{ ip: ips[role] }];
    }
    const bound = bindAddresses(args);
    assert.deepEqual(bound.ips, ips);
    assert.ok(Object.isFrozen(bound.ips));
    assert.deepEqual(bound.records.manager, bindPod(args[1]));
    for (const change of [
      p => { p.after.metadata.uid = args[0].before.metadata.uid; },
      p => { p.after.status.podIP = '127.0.0.8'; p.after.status.podIPs = [{ ip: '127.0.0.8' }]; },
      p => { p.before.status.podIPs.push({ ip: '::1' }); },
      p => { p.after.spec.hostNetwork = true; },
      p => { for (const pod of [p.before,p.after]) {
        pod.status.podIP = ips.capture; pod.status.podIPs = [{ ip: ips.capture }];
      } },
    ]) {
      const copy = structuredClone(args);
      change(copy[1]);
      assert.throws(() => bindAddresses(copy));
    }
    assert.throws(() => bindAddresses(args.slice(1)));
    assert.throws(() => bindAddresses([...args.slice(1), args[1]]));
  } finally { for (const p of pods) p.local.dispose(); }
});

test('manager checks both outbound identities before listening for capture', async t => {
  const { listenManager } = await import('../../../scripts/incident/langfuse-manager-server.mjs');
  const manager = fixture('manager','2'), capture = fixture('capture','1');
  const transfer = fixture('transfer','3'), restore = fixture('restore','4');
  t.after(() => [manager,capture,transfer,restore].forEach(p => p.local.dispose()));
  const self = bindPod(manager.args);
  for (const wrong of ['transfer', 'restore']) {
    const peers = { capture, transfer, restore };
    peers[wrong] = wrong === 'transfer' ? restore : transfer;
    const peer = role => podChannel(manager.local, self.uid, self, bindPod(peers[role].args));
    await assert.rejects(listenManager({ ips, peer, timeoutMs: 2000 }), /channel failure/);
  }
});
