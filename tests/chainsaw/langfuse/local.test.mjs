import test from 'node:test';
import assert from 'node:assert/strict';
import net from 'node:net';
import { randomUUID } from 'node:crypto';
import { tmpdir } from 'node:os';
import { consumeOnce } from '../../../scripts/incident/langfuse-once.mjs';
import { servePermit, localPatch } from '../../../scripts/incident/langfuse-local.mjs';

process.chdir(tmpdir());
const pin = { uid: 'uid', resourceVersion: '12' };
const name = 'langfuse-events-boxp-1285';
const request = { method: 'PATCH', path: `/api/v1/namespaces/langfuse/configmaps/${name}`,
  contentType: 'application/json-patch+json', body: [
    { op: 'test', path: '/metadata/uid', value: pin.uid },
    { op: 'test', path: '/metadata/resourceVersion', value: pin.resourceVersion },
    { op: 'test', path: '/data', value: { state: 'ready' } },
    { op: 'add', path: '/data/spent', value: 'true' },
    { op: 'add', path: '/immutable', value: true },
  ] };
const response = () => ({ status: 200, body: { apiVersion: 'v1', kind: 'ConfigMap',
  metadata: { name, namespace: 'langfuse', uid: pin.uid, resourceVersion: '13', secret: 'hidden' },
  immutable: true, data: { state: 'ready', spent: 'true' }, secret: 'hidden' } });
const path = () => `permit-${randomUUID()}.sock`;
const deadline = () => performance.now() + 1500;
const raw = (p, value) => new Promise((resolve, reject) => {
  const s = net.createConnection(p); let data = '';
  s.on('connect', () => s.end(JSON.stringify(value) + '\n'));
  s.on('data', chunk => { data += chunk; }); s.on('end', () => resolve(data)); s.on('error', reject);
});

test('one verified response crosses the socket, stripped of extra fields and cannot be reused', async () => {
  const p = path(); let calls = 0; const end = deadline();
  const server = await servePermit({ path: p, pin, deadline: end, patch: async input => {
    calls++;
    const { remaining, ...fixed } = input;
    assert.ok(remaining > 0 && remaining <= 1500);
    assert.deepEqual(fixed, request);
    return response();
  } });
  try {
    const patch = localPatch({ path: p, deadline: end });
    const result = await patch(request);
    assert.equal(JSON.stringify(result).includes('hidden'), false);
    assert.deepEqual(result, { status: 200, body: { apiVersion: 'v1', kind: 'ConfigMap',
      metadata: { name, namespace: 'langfuse', uid: pin.uid, resourceVersion: '13' },
      immutable: true, data: { state: 'ready', spent: 'true' } } });
    await assert.rejects(patch(request));
    await assert.rejects(consumeOnce(pin, localPatch({ path: p, deadline: end }), 'capture'));
    assert.equal(calls, 1);
  } finally { await server.close(); }
});

test('wrong role, version and extra fields never reach the API', async () => {
  const p = path(); let calls = 0; const end = deadline();
  const server = await servePermit({ path: p, pin, deadline: end, patch: async () => { calls++; return response(); } });
  try {
    for (const bad of [{ ...request, path: request.path.replace('langfuse-events', 'langfuse-store') },
      { ...request, body: request.body.map((v, i) => i === 1 ? { ...v, value: 'other' } : v) },
      { ...request, extra: true }]) {
      assert.doesNotMatch(await raw(p, bad), /ConfigMap|hidden/);
    }
    assert.equal(calls, 0);
    await consumeOnce(pin, localPatch({ path: p, deadline: end }), 'capture');
    assert.equal(calls, 1);
  } finally { await server.close(); }
});

test('failure, lost or late API response cannot be retried or leak errors', async () => {
  for (const behavior of ['bad', 'lost', 'late']) {
    const p = path(); let calls = 0; const end = performance.now() + (behavior === 'late' ? 80 : 1000);
    const server = await servePermit({ path: p, pin, deadline: end, patch: async () => {
      calls++; if (behavior === 'lost') throw Error('secret-error');
      if (behavior === 'late') await new Promise(resolve => setTimeout(resolve, 120));
      return behavior === 'bad' ? { status: 200, body: { secret: 'secret-error' } } : response();
    } });
    try {
      await assert.rejects(consumeOnce(pin, localPatch({ path: p, deadline: end }), 'capture'), e => !e.message.includes('secret'));
      // A late response can expire the deadline before localPatch even returns.
      await assert.rejects(async () => consumeOnce(pin, localPatch({ path: p, deadline: end }), 'capture'),
        /^(?:Error: )?(?:local|one-time) permit failed$/);
      assert.equal(calls, 1);
    } finally { await server.close(); }
  }
});

test('both endpoints reject invalid or expired deadlines', async () => {
  for (const end of [900000, Infinity, performance.now() - 1]) {
    await assert.rejects(servePermit({ path: path(), pin, patch: async () => response(), deadline: end }));
    assert.throws(() => localPatch({ path: path(), deadline: end }));
  }
});


test('overlapping requests and a disconnected recipient do not replay an acknowledgement', async () => {
  const p = path(); let calls = 0, release; const end = deadline();
  const gate = new Promise(resolve => { release = resolve; });
  const server = await servePermit({ path: p, pin, deadline: end, patch: async () => {
    calls++; await gate; return response();
  } });
  try {
    const first = net.createConnection(p);
    first.on('error', () => {});
    await new Promise(resolve => first.on('connect', resolve));
    first.write(JSON.stringify(request)); first.end();
    while (calls === 0 && performance.now() < end) await new Promise(resolve => setImmediate(resolve));
    assert.equal(calls, 1);
    first.destroy();
    await assert.rejects(consumeOnce(pin, localPatch({ path: p, deadline: end }), 'capture'));
    release();
    await assert.rejects(consumeOnce(pin, localPatch({ path: p, deadline: end }), 'capture'));
    assert.equal(calls, 1);
  } finally { release(); await server.close(); }
});

test('an unused socket stops accepting connections at the deadline', async () => {
  const p = path();
  const server = await servePermit({ path: p, pin, deadline: performance.now() + 150, patch: async () => response() });
  try {
    await new Promise(resolve => setTimeout(resolve, 250));
    await assert.rejects(raw(p, request), e => e.code === 'ENOENT' || e.code === 'ECONNREFUSED');
  } finally { await server.close(); }
});
