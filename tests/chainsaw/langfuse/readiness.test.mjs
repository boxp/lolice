import test from 'node:test';
import tls from 'node:tls';
import { once } from 'node:events';
import assert from 'node:assert/strict';
import { setTimeout as sleep } from 'node:timers/promises';
import { fixture } from './pod-fixture.mjs';
import { bindPod, podChannel } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { awaitListener, exchange, listenChannel, roleLink } from '../../../scripts/incident/langfuse-channel.mjs';

test('only TCP refusal can wait; readiness never dispatches a store operation', async t => {
  const link = roleLink('transfer','store', { capture:'127.0.8.2', manager:'127.0.8.3',
    transfer:'127.0.8.4', restore:'127.0.8.5', store:'127.0.8.6' });
  const a = fixture('transfer','3'), b = fixture('store','4');
  t.after(() => [a,b].forEach(x => x.local.dispose()));
  function options(x,y) {
    const self = bindPod(x.args);
    return { ...podChannel(x.local, self.uid, self, bindPod(y.args)), link,
      timeoutMs: 2000, maxRequest: 1, maxResponse: 1 };
  }
  const client = options(a,b);
  await assert.rejects(awaitListener(client, performance.now()+80));
  let calls = 0;
  const waiting = awaitListener(client, performance.now()+1500);
  await sleep(100);
  const server = await listenChannel(options(b,a), async data => { calls++; return data; });
  t.after(() => server.close());
  await waiting;
  await assert.rejects(awaitListener({ ...client, peerFingerprint: Array(32).fill('00').join(':') },
    performance.now()+1000));
  assert.equal(calls, 0);
  assert.deepEqual(await exchange(client, link.port, Buffer.of(7)), Buffer.of(7));
  assert.equal(calls, 1);
});

test('absent store prevents relay startup before any operation', async () => {
  const { awaitDownstream } = await import('../../../scripts/incident/langfuse-startup.mjs');
  const args = { ips: { capture:'127.0.9.2', manager:'127.0.9.3', transfer:'127.0.9.4',
    restore:'127.0.9.5', store:'127.0.9.6' } };
  const a = fixture('transfer','3'), b = fixture('store','4');
  try {
    const self = bindPod(a.args);
    let checks = 0;
    args.peer = name => {
      assert.equal(name,'store');
      checks++;
      return podChannel(a.local, self.uid, self, bindPod(b.args));
    };
    await assert.rejects(awaitDownstream('transfer', args, performance.now()+100));
    assert.equal(checks,1);
  } finally { a.local.dispose(); b.local.dispose(); }
});

test('missing ALPN, missing acknowledgement and extra bytes abort without reconnecting', async t => {
  const link = roleLink('transfer','store', { capture:'127.0.10.2', manager:'127.0.10.3',
    transfer:'127.0.10.4', restore:'127.0.10.5', store:'127.0.10.6' });
  const a = fixture('transfer','3'), b = fixture('store','4');
  t.after(() => [a,b].forEach(x => x.local.dispose()));
  const from = bindPod(a.args), to = bindPod(b.args);
  const client = { ...podChannel(a.local, from.uid, from, to), link,
    timeoutMs: 1000, maxRequest: 0, maxResponse: 0 };
  for (const [protocols, reply] of [[undefined,[1]], [['boxp-1285-ready'],[]], [['boxp-1285-ready'],[1,1]]]) {
    let connections = 0;
    const server = tls.createServer({ ...podChannel(b.local, to.uid, to, from),
      requestCert: true, ALPNProtocols: protocols }, socket => {
      socket.end(Buffer.from(reply));
    });
    server.on("connection", () => { connections++; });
    server.listen(link.port,link.host);
    await once(server,'listening');
    try {
      await assert.rejects(awaitListener(client, performance.now()+1000));
      assert.equal(connections,1);
    } finally {
      await new Promise(resolve => server.close(resolve));
    }
  }
});

test('only flushed application replies advance shutdown, closing early fails', async t => {
  const link = roleLink('transfer','store', { capture:'127.0.10.2', manager:'127.0.10.3',
    transfer:'127.0.10.4', restore:'127.0.10.5', store:'127.0.10.6' });
  const a = fixture('transfer','3'), b = fixture('store','4');
  t.after(() => [a,b].forEach(x => x.local.dispose()));
  function options(x,y) {
    const self = bindPod(x.args);
    return { ...podChannel(x.local, self.uid, self, bindPod(y.args)), link,
      timeoutMs: 2000, maxRequest: 1, maxResponse: 1 };
  }
  const client = options(a,b);
  for (const complete of [false,true]) {
    const server = await listenChannel(options(b,a), async data => data);
    t.after(() => server.close());
    let done = false;
    const flushed = server.afterReplies(2).then(() => { done = true; });
    await awaitListener(client, performance.now()+1000);
    assert.deepEqual(await exchange(client, link.port, Buffer.of(7)), Buffer.of(7));
    await sleep(10);
    assert.equal(done,false);
    if (complete) {
      await Promise.all([flushed.then(() => server.close()),
        exchange(client, link.port, Buffer.of(8)).then(r => assert.deepEqual(r,Buffer.of(8)))]);
      assert.equal(done,true);
    } else {
      const failed = assert.rejects(flushed);
      await server.close();
      await failed;
    }
  }
  const failing = await listenChannel({ ...options(b,a), timeoutMs: 300 }, async () => {
    throw Error('synthetic failure');
  });
  t.after(() => failing.close());
  const timedOut = assert.rejects(failing.afterReplies(2));
  await assert.rejects(exchange(client, link.port, Buffer.of(9)));
  await timedOut;
  assert.equal(failing.closed, true);
});
