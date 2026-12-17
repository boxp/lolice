import { test } from 'node:test';
import assert from 'node:assert/strict';
import { X509Certificate } from 'node:crypto';
import { identity } from '../../../argoproj/langfuse/files/langfuse-identity.mjs';
import { listenChannel, exchange } from '../../../scripts/incident/langfuse-channel.mjs';

const pin = cert => new X509Certificate(cert).fingerprint256;
const limits = { maxRequest: 16, maxResponse: 16, timeoutMs: 1500 };

for (const [src, dst] of [['capture', 'manager'], ['manager', 'transfer'], ['manager', 'restore'], ['transfer', 'store']]) {
  test(src + ' to ' + dst + ' with independently issued certificates', async t => {
    const a = identity(src), b = identity(dst), replacement = identity(src);
    t.after(() => [a, b, replacement].forEach(x => x.dispose()));
    const connect = x => ({ ...limits, ...x.channel(dst, b.cert, pin(b.cert)) });
    let calls = 0;
    const server = await listenChannel({ ...limits, ...b.channel(src, a.cert, pin(a.cert)) },
      data => { calls++; return data; });
    try {
      await assert.rejects(exchange(connect(replacement), server.port, Buffer.of(2)));
      assert.deepEqual(await exchange(connect(a), server.port, Buffer.of(1)), Buffer.of(1));
      assert.equal(calls, 1);
    } finally { await server.close(); }
  });
}

test('rejects role confusion, wrong pin, multi-PEM and key material', t => {
  assert.throws(() => identity('unknown'));
  const a = identity('capture'), b = identity('manager'), c = identity('store');
  t.after(() => [a, b, c].forEach(x => x.dispose()));
  assert.equal(new X509Certificate(a.cert).ca, false);
  assert.deepEqual(Object.keys(JSON.parse(JSON.stringify(a))), ['cert']);
  assert.throws(() => a.channel('store', c.cert, pin(c.cert)));
  assert.throws(() => a.channel('manager', c.cert, pin(c.cert)));
  assert.throws(() => a.channel('manager', b.cert, pin(c.cert)));
  for (const extra of [c.cert, Buffer.from('-----BEGIN PRIVATE KEY-----\n')]) {
    assert.throws(() => a.channel('manager', Buffer.concat([b.cert, extra]), pin(b.cert)));
  }
});

test('disposal clears the shared key buffer and prevents reuse', () => {
  const a = identity('capture'), b = identity('manager');
  const options = () => a.channel('manager', b.cert, pin(b.cert));
  const { key } = options();
  a.dispose();
  assert.ok(key.every(byte => byte === 0));
  assert.throws(options);
  b.dispose();
});

test('separate capture and manager processes share only public certificates and routing data', async t => {
  const { fork } = await import('node:child_process');
  const { once } = await import('node:events');
  const child = fork(new URL('./identity-manager.mjs', import.meta.url), [], {
    stdio: ['ignore', 'ignore', 'ignore', 'ipc'], timeout: 5000, env: {},
  });
  t.after(() => { if (child.exitCode === null) child.kill(); });
  const exit = once(child, 'exit');
  const a = identity('capture');
  t.after(() => a.dispose());
  const ready = once(child, 'message');
  child.send({ cert: a.cert.toString(), pin: pin(a.cert) });
  const [reply] = await Promise.race([ready, exit.then(() => { throw Error('early exit'); })]);
  assert.deepEqual(Object.keys(reply).sort(), ['cert', 'pin', 'port']);
  const client = { ...limits, ...a.channel('manager', Buffer.from(reply.cert), reply.pin) };
  assert.deepEqual(await exchange(client, reply.port, Buffer.of(42)), Buffer.of(43));
  child.send('stop');
  assert.deepEqual(await exit, [0, null]);
});
