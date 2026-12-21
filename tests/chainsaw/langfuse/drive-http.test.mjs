import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mockDrive } from './drive-http.mjs';

const counts = {
  'quota-changed': 3, 'redirect-GET': 1, 'redirect-POST': 4, 'redirect-PUT': 5,
  'lost-GET': 1, 'lost-POST': 4, 'lost-PUT': 5, ok: 7,
};
for (const [fault, count] of Object.entries(counts))
  test('broker HTTP ' + fault, async t => {
    const drive = await mockDrive(fault);
    t.after(() => drive.close());
    const data = Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(256)]);
    const pending = drive.store(data);
    const paths = ['GET /drive/v3/files/root', 'GET /drive/v3/about', 'GET /drive/v3/about',
      'POST /upload/drive/v3/files', 'PUT /session', 'GET /drive/v3/files/fixture_1', 'GET /drive/v3/files/fixture_1'];
    if (fault === 'ok') {
      const fetch = await pending;
      assert.deepEqual(drive.calls, paths.slice(0, 6));
      assert.deepEqual(await fetch(), data);
    } else await assert.rejects(pending);
    assert.deepEqual(drive.calls, paths.slice(0, count));
  });

import { mkdtempSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { identities } from './channel-fixture.mjs';
import { dedicatedStore } from '../../../scripts/incident/langfuse-store.mjs';

for (const fault of ['redirect-POST', 'lost-POST', 'redirect-PUT', 'lost-PUT'])
  test('dedicated store aborts once: ' + fault, async t => {
    const dir = mkdtempSync(join(tmpdir(), 'store-'));
    t.after(() => rmSync(dir, { recursive: true, force: true }));
    const tls = identities(dir, ['google']).google;
    const drive = await mockDrive(fault, tls);
    t.after(() => drive.close());
    let reads = 0;
    const store = dedicatedStore(() => {
      reads++;
      return { client_id: 'fixture', client_secret: 'synthetic', token: '{"refresh_token":"fixture"}' };
    }, { ca: tls.ca, port: drive.port });
    await assert.rejects(store(Buffer.alloc(100)));
    assert.equal(reads, 0);
    const data = Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(256)]);
    await assert.rejects(store(data));
    await assert.rejects(store(data));
    assert.equal(reads, 1);
    const expected = ['POST /token', 'GET /drive/v3/files/root', 'GET /drive/v3/about',
      'GET /drive/v3/about', 'POST /upload/drive/v3/files'];
    if (fault.endsWith('PUT')) expected.push('PUT /upload/drive/v3/files');
    assert.deepEqual(drive.calls, expected);
  });

test('drive.file: an unreadable root passes over TLS, any other refusal stops before the upload', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'store-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const tls = identities(dir, ['google']).google;
  const data = Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(8 * 1024 ** 2 + 256, 3)]);
  const open = async fault => {
    const drive = await mockDrive(fault, tls);
    t.after(() => drive.close());
    const store = dedicatedStore(() => ({ client_id: 'fixture', client_secret: 'synthetic',
      token: '{"refresh_token":"fixture"}' }), { ca: tls.ca, port: drive.port });
    return { drive, store };
  };
  const { drive, store } = await open('unseen-root');
  assert.deepEqual(await (await store(data))(), data);
  assert.equal(drive.calls.filter(c => c.startsWith('POST /upload')).length, 1);
  for (const fault of ['missing-about', 'denied-root']) {
    const { drive, store } = await open(fault);
    await assert.rejects(store(data));
    assert.ok(!drive.calls.some(c => c.includes('/upload/')));
  }
});

// BOXP-1347: expected values come from the spec note (langfuse-minio-preflight, 保存後の検査と失敗段階の記録).
test('dedicated store over TLS: a just-created file without SHA-256 is stored and read back', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'store-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const tls = identities(dir, ['google']).google;
  const drive = await mockDrive('fresh-file', tls);
  t.after(() => drive.close());
  const store = dedicatedStore(() => ({ client_id: 'fixture', client_secret: 'synthetic',
    token: '{"refresh_token":"fixture"}' }), { ca: tls.ca, port: drive.port });
  const data = Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(256, 5)]);
  assert.deepEqual(await (await store(data))(), data);
});

test('dedicated store over TLS: a failure keeps only the fixed stage and HTTP status', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'store-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const tls = identities(dir, ['google']).google;
  const data = Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(256, 5)]);
  const expected = { 'denied-root': ['root', 403], 'redirect-POST': ['start', 307], 'lost-PUT': ['complete', 'none'],
    'bad-token': ['token', 403], 'token-scope': ['token', 'none'] };
  for (const [fault, [stage, status]] of Object.entries(expected)) {
    const drive = await mockDrive(fault === 'bad-token' ? 'ok' : fault, tls);
    t.after(() => drive.close());
    const store = dedicatedStore(() => ({ client_id: 'fixture', client_secret: 'synthetic',
      token: JSON.stringify({ refresh_token: fault === 'bad-token' ? 'other' : 'fixture' }) }), { ca: tls.ca, port: drive.port });
    const error = await store(data).then(() => null, e => e);
    assert.equal(error?.message, 'Drive store failed', fault);
    assert.deepEqual({ stage: error.stage, status: error.status }, { stage, status }, fault);
    assert.deepEqual(Object.keys(error).sort(), ['stage', 'status'], fault);
  }
});

// BOXP-1347 write rehearsal over the dedicated TLS transport (spec: 実Driveへの書込み予行).
import { authorize } from '../../../scripts/incident/langfuse-oauth.mjs';
import { rehearsalBytes, rehearseDrive } from '../../../scripts/incident/langfuse-direct.mjs';
for (const [fault, expected] of Object.entries({
  'fresh-file': null,
  'delete-denied': { stage: 'delete', status: 403, created: true, deleted: false },
}))
  test('write rehearsal over TLS: ' + fault, async t => {
    const dir = mkdtempSync(join(tmpdir(), 'store-'));
    t.after(() => rmSync(dir, { recursive: true, force: true }));
    const tls = identities(dir, ['google']).google;
    const drive = await mockDrive(fault, tls);
    t.after(() => drive.close());
    const request = await authorize({ client_id: 'fixture', client_secret: 'synthetic', token: '{"refresh_token":"fixture"}' },
      { ca: tls.ca, port: drive.port });
    const result = await rehearseDrive(rehearsalBytes(), request).then(() => null,
      e => ({ stage: e.stage, status: e.status, created: e.created, deleted: e.deleted }));
    assert.deepEqual(result, expected);
    const tail = ['GET /drive/v3/files/fixture_1', 'GET /drive/v3/files/fixture_1', 'DELETE /drive/v3/files/fixture_1'];
    assert.deepEqual(drive.calls, ['POST /token', 'GET /drive/v3/files/root', 'GET /drive/v3/about', 'GET /drive/v3/about',
      'POST /upload/drive/v3/files', 'PUT /upload/drive/v3/files', ...tail, ...(expected ? [] : ['GET /drive/v3/files/fixture_1'])]);
  });
