import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { storeDirect, rehearseDrive } from '../../../scripts/incident/langfuse-direct.mjs';

// Expected values come from the spec note langfuse-minio-preflight
// "BOXP-1347 アップロード開始応答の Location 構造照合".
const prefix = 'https://www.googleapis.com/upload/drive/v3/files';
const input = Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(100, 3)]);
function fixture(location, name = 'BOXP-1285.bin') {
  const calls = [];
  let stored = Buffer.alloc(0), gone = false;
  const json = value => ({status: 200, headers: {}, body: Buffer.from(JSON.stringify(value))});
  const request = async req => {
    calls.push(req);
    const u = new URL(req.url);
    if (u.pathname.endsWith('/root')) return json({mimeType: 'application/vnd.google-apps.folder', shared: false, trashed: false});
    if (u.pathname.endsWith('/about')) return json({storageQuota: {limit: '6000000000000', usage: '1'}});
    if (req.method === 'POST') return {status: 200, headers: {location}, body: Buffer.alloc(0)};
    if (req.method === 'PUT') { stored = req.body; return json({id: 'f_1'}); }
    if (req.method === 'DELETE') { gone = true; return {status: 204, headers: {}, body: Buffer.alloc(0)}; }
    if (gone) return {status: 404, headers: {}, body: Buffer.from('{}')};
    if (!u.searchParams.has('alt')) return json({id: 'f_1', name, size: String(stored.length), shared: false, trashed: false,
      md5Checksum: createHash('md5').update(stored).digest('hex')});
    const [a, z] = req.headers.range.slice(6).split('-').map(Number);
    return {status: 206, headers: {'content-range': `bytes ${a}-${z}/${stored.length}`}, body: stored.subarray(a, z + 1)};
  };
  return {calls, request};
}

for (const [label, query] of [
  ['unreserved id characters', '?uploadType=resumable&upload_id=AB.c~d-_9'],
  ['reversed order', '?upload_id=x&uploadType=resumable'],
  ['an extra parameter', '?uploadType=resumable&upload_id=x&upload_protocol=resumable'],
]) {
  test(`accepts a Location with ${label}`, async () => {
    const f = fixture(prefix + query);
    assert.deepEqual(await (await storeDirect(input, f.request, 0))(), input);
    const put = new URL(f.calls.find(x => x.method === 'PUT').url);
    const expected = new URL(prefix + query);
    assert.equal(put.origin + put.pathname, prefix);
    assert.deepEqual([...put.searchParams].sort(), [...expected.searchParams].sort());
  });
}

const rejects = {
  origin: ['https://evil.example/upload/drive/v3/files?uploadType=resumable&upload_id=x',
    'http://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=x',
    'https://www.googleapis.com:8443/upload/drive/v3/files?uploadType=resumable&upload_id=x',
    'https://user@www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=x',
    prefix + '?uploadType=resumable&upload_id=x#f'],
  path: ['https://www.googleapis.com/upload/drive/v2/files?uploadType=resumable&upload_id=x'],
  type: [prefix + '?uploadType=multipart&upload_id=x', prefix + '?uploadType=resumable&uploadType=resumable&upload_id=x'],
  id: [prefix + '?uploadType=resumable', prefix + '?uploadType=resumable&upload_id=x&upload_id=y',
    prefix + '?uploadType=resumable&upload_id=a%2Fb', prefix + '?uploadType=resumable&upload_id=' + 'a'.repeat(4097)],
  extra: [prefix + '?uploadType=resumable&upload_id=x&a=b%20c', prefix + '?uploadType=resumable&upload_id=x&1x=y',
    prefix + '?uploadType=resumable&upload_id=x&k=1&k=2'],
  form: ['not a url'],
};
for (const [part, locations] of Object.entries(rejects)) {
  test(`rejects a Location with part=${part} before any PUT`, async () => {
    for (const location of locations) {
      const f = fixture(location);
      const error = await storeDirect(input, f.request, 0).then(() => null, e => e);
      assert.ok(error, location);
      assert.deepEqual([error.message, error.stage, error.status, error.part], ['transfer rejected', 'session', 200, part], location);
      assert.equal(f.calls.filter(x => x.method === 'PUT').length, 0);
      assert.ok(!JSON.stringify({...error, m: error.message}).includes('upload_id'));
    }
  });
}

test('the rehearsal reports part only for a session failure', async () => {
  const bytes = Buffer.concat([Buffer.from('LFREHR01'), Buffer.alloc(4088, 1)]);
  const bad = await rehearseDrive(bytes, fixture(prefix + '?uploadType=multipart&upload_id=x', 'BOXP-1347-rehearsal.bin').request).then(() => null, e => e);
  assert.deepEqual([bad.stage, bad.status, bad.part, bad.created, bad.deleted], ['session', 200, 'type', false, false]);
  await rehearseDrive(bytes, fixture(prefix + '?upload_id=x&uploadType=resumable', 'BOXP-1347-rehearsal.bin').request);
});
