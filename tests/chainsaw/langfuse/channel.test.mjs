import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { X509Certificate } from 'node:crypto';
import { mkdtempSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import tls from 'node:tls';
import { identities } from './channel-fixture.mjs';
import { listenChannel, exchange, exchangeWhenReady } from '../../../scripts/incident/langfuse-channel.mjs';

let dir, a, b, c;
const pin = x => new X509Certificate(x.cert).fingerprint256;
const options = (identity, peer) => ({ ...identity, peerFingerprint: pin(peer), maxRequest: 32, maxResponse: 32, timeoutMs: 300 });
before(() => { dir = mkdtempSync(join(tmpdir(), 'channel-')); ({ a, b, c } = identities(dir, ['a', 'b', 'c'])); });
after(() => rmSync(dir, { recursive: true, force: true }));

test('mutual TLS exchanges binary and empty buffers', async () => {
  const server = await listenChannel(options(a, b), async data => Buffer.from(data).reverse());
  try {
    assert.deepEqual(await exchange(options(b, a), server.port, Buffer.from([0, 1, 255])), Buffer.from([255, 1, 0]));
    assert.deepEqual(await exchange(options(b, a), server.port, Buffer.alloc(0)), Buffer.alloc(0));
  } finally { await server.close(); }
});

test('rejects wrong client and server pins before handler', async () => {
  let called = 0;
  const server = await listenChannel(options(a, b), async data => { called++; return data; });
  try {
    await assert.rejects(exchange(options(c, a), server.port, Buffer.of(1)));
    await assert.rejects(exchange(options(b, c), server.port, Buffer.of(1)));
    assert.equal(called, 0);
  } finally { await server.close(); }
});

test('rejects oversized input and response, handler failures and invalid options', async () => {
  const server = await listenChannel(options(a, b), async data => data.length === 1 ? Buffer.alloc(33) : Promise.reject(new Error('secret')));
  try {
    await assert.rejects(exchange(options(b, a), server.port, Buffer.alloc(33)));
    await assert.rejects(exchange(options(b, a), server.port, Buffer.of(1)));
    await assert.rejects(exchange(options(b, a), server.port, Buffer.of(1, 2)), error => !error.message.includes('secret'));
    await assert.rejects(exchange({ ...options(b, a), timeoutMs: 0 }, server.port, Buffer.of(1)));
  } finally { await server.close(); }
});

test('rejects truncated request and times out stalled handler', async () => {
  let called = 0;
  const server = await listenChannel(options(a, b), async () => { called++; return new Promise(() => {}); });
  try {
    await new Promise((resolve, reject) => {
      const socket = tls.connect({ host: '127.0.0.1', port: server.port, servername: 'localhost', ...b, minVersion: 'TLSv1.3', maxVersion: 'TLSv1.3' }, () => socket.end(Buffer.from([0, 0])));
      socket.on('error', reject); socket.on('close', resolve);
    });
    assert.equal(called, 0);
    await assert.rejects(exchange(options(b, a), server.port, Buffer.of(1)));
  } finally { await server.close(); }
});

test('rejects untrusted CA and an oversized declared request', async () => {
  const otherDir = mkdtempSync(join(dir, 'channel-other-'));
  const other = identities(otherDir, ['other']).other;
  let called = 0;
  const server = await listenChannel(options(a, b), async data => { called++; return data; });
  try {
    await assert.rejects(exchange(options(other, a), server.port, Buffer.of(1)));
    await new Promise((resolve, reject) => {
      const socket = tls.connect({ host: '127.0.0.1', port: server.port, servername: 'localhost', ...b, minVersion: 'TLSv1.3', maxVersion: 'TLSv1.3' }, () => socket.write(Buffer.from([0, 0, 0, 33])));
      socket.on('error', reject); socket.on('close', resolve);
    });
    assert.equal(called, 0);
  } finally { await server.close(); rmSync(otherDir, { recursive: true, force: true }); }
});

test('rejects truncated and oversized responses', async () => {
  for (const bytes of [Buffer.from([0, 0, 0, 2, 1]), Buffer.from([0, 0, 0, 33])]) {
    const server = tls.createServer({ ...a, requestCert: true, rejectUnauthorized: true, minVersion: 'TLSv1.3', maxVersion: 'TLSv1.3' }, socket => socket.once('data', () => socket.end(bytes)));
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    try { await assert.rejects(exchange(options(b, a), server.address().port, Buffer.of(1))); }
    finally { await new Promise(resolve => server.close(resolve)); }
  }
});

test('no preparation on missing or malformed readiness, clear buffers even on lost receipt', async () => {
  let calls = 0;
  for (const ready of [null, 0, 1]) {
    const payload = Buffer.of(42);
    const server = tls.createServer({ ...a, requestCert: true, rejectUnauthorized: true,
      minVersion: 'TLSv1.3', maxVersion: 'TLSv1.3' }, socket => {
      socket.on('error', () => {});
      if (ready !== null) socket.write(Buffer.of(ready));
      socket.once('data', () => socket.destroy());
    });
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    try {
      await assert.rejects(exchangeWhenReady(options(b, a), server.address().port, async () => {
        calls++;
        return payload;
      }));
      assert.equal(calls, ready === 1 ? 1 : 0);
      assert.equal(payload[0], ready === 1 ? 0 : 42);
    } finally { await new Promise(resolve => server.close(resolve)); }
  }
});

test('authenticated delivery bounds each TLS write and clears the source', async t => {
  const size = 256 * 1024 + 1;
  const payload = Buffer.alloc(size, 42);
  const optionsFor = (x, y) => ({ ...options(x, y), maxRequest: size, timeoutMs: 3000 });
  const connect = tls.connect;
  let largest = 0, deliveries = 0;
  t.mock.method(tls, 'connect', (...args) => {
    const socket = connect(...args);
    const write = socket.write.bind(socket);
    socket.write = (data, ...rest) => {
      largest = Math.max(largest, data.length);
      return write(data, ...rest);
    };
    return socket;
  });
  const server = await listenChannel({ ...optionsFor(a, b), signalReady: true }, data => {
    deliveries++;
    assert.deepEqual(data, Buffer.alloc(size, 42));
    return Buffer.of(1);
  });
  try {
    assert.deepEqual(await exchangeWhenReady(optionsFor(b, a), server.port, async () => payload), Buffer.of(1));
    assert.equal(deliveries, 1);
    assert.deepEqual(payload, Buffer.alloc(size));
    assert.ok(largest > 0 && largest <= 65536, String(largest));
  } finally { await server.close(); }
});

test('disconnect during a large authenticated write clears the entire source', async () => {
  const payload = Buffer.alloc(8 * 1024 ** 2, 42);
  const server = tls.createServer({ ...a, requestCert: true, rejectUnauthorized: true,
    minVersion: 'TLSv1.3', maxVersion: 'TLSv1.3' }, socket => {
    socket.on('error', () => {});
    socket.write(Buffer.of(1));
    socket.once('data', () => socket.destroy());
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  try {
    await assert.rejects(exchangeWhenReady({ ...options(b, a), maxRequest: payload.length,
      timeoutMs: 3000 }, server.address().port, async () => payload));
    assert.equal(payload.every(x => x === 0), true);
  } finally { await new Promise(resolve => server.close(resolve)); }
});

test('stalled TLS write clears the source by the time timeout is reported', async t => {
  const payload = Buffer.alloc(32, 42);
  const connect = tls.connect;
  let stalled = false;
  t.mock.method(tls, 'connect', (...args) => {
    const socket = connect(...args);
    const write = socket.write.bind(socket);
    socket.write = (data, ...rest) => {
      if (data.length === payload.length) { stalled = true; return false; }
      return write(data, ...rest);
    };
    return socket;
  });
  const server = await listenChannel({ ...options(a, b), timeoutMs: 2000, signalReady: true }, () => Buffer.of(1));
  try {
    await assert.rejects(exchangeWhenReady(options(b, a), server.port, async () => payload));
    assert.equal(stalled, true);
    assert.equal(payload.every(x => x === 0), true);
  } finally { await server.close(); }
});
