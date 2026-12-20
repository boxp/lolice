import test from 'node:test';
import assert from 'node:assert/strict';
import https from 'node:https';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createPatch } from '../../../scripts/incident/langfuse-api.mjs';
import { captureOnce } from '../../../scripts/incident/langfuse-once.mjs';

const path = '/api/v1/namespaces/langfuse/configmaps/langfuse-events-boxp-1285';
const pin = { uid: 'synthetic-uid', resourceVersion: '1' };
const ack = { kind: 'ConfigMap', apiVersion: 'v1', metadata: { name: 'langfuse-events-boxp-1285', namespace: 'langfuse', uid: pin.uid, resourceVersion: '2' }, immutable: true, data: { state: 'ready', spent: 'true' } };
const request = { method: 'PATCH', path, contentType: 'application/json-patch+json', body: [{ op: 'test', path: '/data', value: { state: 'ready' } }] };

test('single fixed HTTPS PATCH and failure boundaries', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'langfuse-tls-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', join(dir, 'key'), '-out', join(dir, 'cert'), '-days', '1', '-subj', '/CN=kubernetes.default.svc', '-addext', 'subjectAltName=DNS:kubernetes.default.svc'], { stdio: 'ignore' });
  const key = readFileSync(join(dir, 'key'));
  const ca = readFileSync(join(dir, 'cert'));
  let mode = 'ok', calls = [], sni;
  const server = https.createServer({ key, cert: ca }, (req, res) => {
    sni = req.socket.servername;
    const chunks = [];
    req.on('data', c => chunks.push(c));
    req.on('end', () => {
      calls.push({ method: req.method, url: req.url, headers: req.headers, body: JSON.parse(Buffer.concat(chunks)) });
      if (mode === 'cut') return req.socket.destroy();
      if (mode === 'hang') return;
      if (mode === 'redirect') { res.writeHead(307, { location: '/elsewhere' }); return res.end(); }
      if (mode === 'large') { res.writeHead(200, { 'content-type': 'application/json' }); return res.end(' '.repeat(65537)); }
      if (mode === 'badjson') { res.writeHead(200, { 'content-type': 'application/json' }); return res.end('invalid'); }
      if (mode === 'wrongtype') { res.writeHead(200, { 'content-type': 'text/plain' }); return res.end(JSON.stringify(ack)); }
      res.writeHead(200, { 'content-type': 'application/json' }); res.end(JSON.stringify(ack));
    });
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => { server.closeAllConnections(); server.close(); });
  const opts = { serviceIP: '127.0.0.1', port: server.address().port, ca, token: 'synthetic-token', timeoutMs: 1500, testOnly: true };
  const patch = createPatch(opts);
  assert.deepEqual(await patch(request), { status: 200, body: ack });
  assert.equal(sni, 'kubernetes.default.svc');
  assert.equal(calls.length, 1);
  assert.equal(calls[0].method, 'PATCH'); assert.equal(calls[0].url, path);
  assert.equal(calls[0].headers.authorization, 'Bearer synthetic-token');
  assert.equal(calls[0].headers['content-type'], 'application/json-patch+json');
  assert.deepEqual(calls[0].body, request.body);
  for (mode of ['redirect', 'cut', 'hang', 'large', 'badjson', 'wrongtype']) {
    const before = calls.length;
    await assert.rejects(createPatch({ ...opts, timeoutMs: mode === "hang" ? 250 : 1500 })(request), { message: 'API patch failed' });
    assert.equal(calls.length, before + 1, mode);
  }
  mode = 'ok';
  const storePath = '/api/v1/namespaces/codex-drive-backup/configmaps/langfuse-store-boxp-1285';
  await createPatch({ ...opts, role: 'store' })({ ...request, path: storePath });
  assert.equal(calls.at(-1).url, storePath);
  await assert.rejects(createPatch({ ...opts, role: 'store' })(request));
  assert.throws(() => createPatch({ ...opts, role: 'other' }));
  await assert.rejects(patch(request), { message: 'API patch failed' });
  await assert.rejects(createPatch({ ...opts, ca: Buffer.from('wrong') })(request), { message: 'API patch failed' });
  for (const bad of [{ ...request, path: '/other' }, { ...request, method: 'GET' }, { ...request, contentType: 'text/plain' }]) {
    const before = calls.length;
    await assert.rejects(createPatch(opts)(bad), { message: 'API patch failed' });
    assert.equal(calls.length, before);
  }
  await assert.rejects(captureOnce(pin, createPatch(opts), { list() { throw Error('synthetic'); } }), { message: 'one-time capture failed' });
  assert.equal(calls.at(-1).body.length, 5);
});

test('production endpoint cannot use test endpoint overrides', () => {
  for (const opts of [
    { serviceIP: '127.0.0.1', ca: 'ca', token: 'token' },
    { serviceIP: '10.0.0.1', port: 1234, ca: 'ca', token: 'token' },
    { serviceIP: '10.96.0.2', ca: 'ca', token: 'token' },
    { serviceIP: 'example.com', ca: 'ca', token: 'token' },
    { serviceIP: '10.0.0.1', testOnly: true, port: 1234, ca: 'ca', token: 'token' },
  ]) assert.throws(() => createPatch(opts), { message: 'API patch failed' });
});
