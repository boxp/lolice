import test from 'node:test';
import assert from 'node:assert/strict';
import { setTimeout as sleep } from 'node:timers/promises';
import { relayHandler, listenRestore } from '../../../scripts/incident/langfuse-roles.mjs';
import { fixture } from './pod-fixture.mjs';
import { bindPod, podChannel } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { exchange, roleLink } from '../../../scripts/incident/langfuse-channel.mjs';

const sealed = () => Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(61)]);
const read = () => Buffer.alloc(0);
test('relay forwards only one write and one subsequent read, including concurrent requests', async () => {
  const hold = Promise.withResolvers();
  const calls = [];
  const relay = relayHandler(async data => {
    calls.push(data.length);
    if (!data.length) return sealed();
    await hold.promise;
    return Buffer.of(1);
  });
  await assert.rejects(relay(read()));
  await assert.rejects(relay(Buffer.alloc(69)));
  const first = relay(sealed());
  await assert.rejects(relay(sealed()));
  await assert.rejects(relay(read()));
  hold.resolve();
  assert.deepEqual(await first, Buffer.of(1));
  const result = await Promise.allSettled([relay(read()), relay(read())]);
  assert.deepEqual(result.filter(r => r.status === 'fulfilled').map(r => r.value), [sealed()]);
  await assert.rejects(relay(sealed()));
  assert.deepEqual(calls, [69, 0]);
});

test('relay never retries an unacknowledged write', async () => {
  let calls = 0;
  const relay = relayHandler(async () => { calls++; return Buffer.of(0); });
  await assert.rejects(relay(sealed()));
  await assert.rejects(relay(sealed()));
  await assert.rejects(relay(read()));
  assert.equal(calls, 1);
});

test('idle restore closes at deadline even without a client', async t => {
  const ips = { capture:'127.0.3.2', manager:'127.0.3.3', transfer:'127.0.3.4',
    restore:'127.0.3.5', store:'127.0.3.6' };
  const a = fixture('manager','2'), b = fixture('restore','4');
  t.after(() => [a,b].forEach(p => p.local.dispose()));
  const peer = (p,q) => {
    const self = bindPod(p.args);
    return podChannel(p.local, self.uid, self, bindPod(q.args));
  };
  const server = await listenRestore({ ips, peer: () => peer(b,a), timeoutMs: 100,
    restore: () => assert.fail() });
  t.after(() => server.close());
  await sleep(200);
  assert.equal(server.closed, true);
  await assert.rejects(exchange({ ...peer(a,b), link: roleLink('manager','restore',ips),
    maxRequest: 1, maxResponse: 1, timeoutMs: 500 }, server.port, Buffer.of(1)));
});

test('closing an unused manager settles completion as failure', async t => {
  const { listenManager } = await import('../../../scripts/incident/langfuse-manager-server.mjs');
  const ips = { capture:'127.0.4.2', manager:'127.0.4.3', transfer:'127.0.4.4',
    restore:'127.0.4.5', store:'127.0.4.6' };
  const pods = Object.fromEntries(Object.keys(ips).map((role,i) => [role, fixture(role,String(i+1))]));
  t.after(() => Object.values(pods).forEach(p => p.local.dispose()));
  const self = bindPod(pods.manager.args);
  const server = await listenManager({ ips, timeoutMs: 100,
    peer: role => podChannel(pods.manager.local, self.uid, self, bindPod(pods[role].args)) });
  t.after(() => server.close());
  await assert.rejects(Promise.race([server.completed, sleep(300)]), /closed/);
});

test('incomplete public projection prevents rehearsal before storage', async () => {
  const { mockRoundtrip } = await import('./mock-roundtrip.mjs');
  const { tmpdir } = await import('node:os');
  await assert.rejects(mockRoundtrip(Buffer.alloc(0), {
    root: tmpdir(), omitStore: true,
  }), /invalid public projection/);
});
