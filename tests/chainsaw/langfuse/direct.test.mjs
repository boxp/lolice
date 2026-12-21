import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { storeDirect } from '../../../scripts/incident/langfuse-direct.mjs';

const width = 8 * 1024 * 1024;
const input = Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(width + 70, 7)]);
function fixture(fault = '') {
  const calls = [], chunks = [];
  const request = async req => {
    calls.push(req);
    assert.ok(Buffer.isBuffer(req.body));
    const u = new URL(req.url);
    const json = value => ({status: 200, headers: {}, body: Buffer.from(JSON.stringify(value))});
    if (fault === 'throw') throw Error('secret details');
    if (fault === 'redirect') return {status: 307, headers: {location: 'https://evil.example/'}, body: Buffer.alloc(0)};
    if (fault === 'unseen' && u.pathname.endsWith('/root') || fault === 'missing' && u.pathname.endsWith('/about'))
      return {status: 404, headers: {}, body: Buffer.from('{}')};
    if (u.pathname.endsWith('/root')) return json({mimeType: 'application/vnd.google-apps.folder', shared: fault === 'root' ? undefined : false, trashed: false});
    if (u.pathname.endsWith('/about')) return json({storageQuota: fault === 'quota' && calls.length === 3 ? {limit: '9000000000'} : {limit: fault === 'free' ? '4100000000000' : '6000000000000', usage: fault === 'used' ? '1700000000000' : '1'}});
    if (req.method === 'POST' && fault === 'start403') return {status: 403, headers: {}, body: Buffer.from('{}')};
    if (req.method === 'POST') return {status: 200, headers: {location: fault === 'session' ? 'https://evil.example/upload/drive/v3/files?uploadType=resumable&upload_id=x' : 'https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=x'}, body: Buffer.alloc(0)};
    if (req.method === 'PUT') {
      chunks.push(req.body);
      const end = chunks.reduce((n, x) => n + x.length, 0);
      if (end < input.length) return {status: 308, headers: {range: fault === 'range' ? 'bytes=0-0' : `bytes=0-${end - 1}`}, body: Buffer.alloc(0)};
      return {...json({id: 'fixture_1'}), status: fault === 'unseen' ? 201 : 200};
    }
    const data = Buffer.concat(chunks);
    if (!u.searchParams.has('alt')) {
      // Google Drive may not have SHA-256 yet for a just-created file; MD5 is always present.
      const meta = {id: 'fixture_1', name: 'BOXP-1285.bin', size: String(data.length), shared: fault === 'public', trashed: false,
        md5Checksum: fault === 'md5' ? 'bad' : createHash('md5').update(data).digest('hex'),
        sha256Checksum: fault === 'sha' ? 'bad' : createHash('sha256').update(data).digest('hex')};
      if (fault === 'nosha') delete meta.sha256Checksum;
      if (fault === 'nomd5') delete meta.md5Checksum;
      return json(meta);
    }
    const [a, z] = req.headers.range.slice(6).split('-').map(Number);
    return {status: 206, headers: {'content-range': `bytes ${a}-${z}/${data.length}`}, body: fault === 'download' ? Buffer.alloc(z-a+1) : data.subarray(a,z+1)};
  };
  return {calls, request};
}
test('stores sequential chunks and reads back once', async () => {
  const f = fixture();
  const read = await storeDirect(input, f.request, 0);
  assert.deepEqual(await read(), input);
  await assert.rejects(read());
  assert.equal(f.calls.filter(x => x.method === 'POST').length, 1);
  const puts = f.calls.filter(x => x.method === 'PUT');
  assert.equal(puts.length, 2);
  assert.equal(puts[0].headers['content-range'], `bytes 0-${width - 1}/${input.length}`);
  assert.equal(puts[1].headers['content-range'], `bytes ${width}-${input.length - 1}/${input.length}`);
  assert.equal(f.calls.filter(x => new URL(x.url).pathname.endsWith('/about')).length, 2);
});
test('a root the drive.file scope cannot read is allowed, and 201 completes the upload', async () => {
  const f = fixture('unseen');
  assert.deepEqual(await (await storeDirect(input, f.request, 0))(), input);
});
test('rejects invalid preflight, session, ranges and metadata without retry', async () => {
  for (const fault of ['free', 'used', 'root', 'missing', 'quota', 'session', 'range', 'sha', 'public', 'throw', 'redirect']) {
    const f = fixture(fault);
    await assert.rejects(storeDirect(input, f.request, 0), {message: 'transfer rejected'});
    if (['free', 'used', 'root', 'missing', 'quota'].includes(fault)) assert.equal(f.calls.filter(x => x.method === 'POST').length, 0);
    if (fault === 'session') assert.equal(f.calls.filter(x => x.method === 'PUT').length, 0);
  }
});
test('validates input and reservation before requests', async () => {
  for (const reserved of [-1, 1.5, Number.MAX_SAFE_INTEGER + 1, undefined]) {
    const f = fixture(); await assert.rejects(storeDirect(input, f.request, reserved)); assert.equal(f.calls.length, 0);
  }
  const f = fixture(); await assert.rejects(storeDirect(Buffer.alloc(100), f.request, 0)); assert.equal(f.calls.length, 0);
});
test('failed readback cannot be repeated', async () => {
  const f = fixture('download'); const read = await storeDirect(input, f.request, 0);
  await assert.rejects(read(), {message: 'transfer rejected'});
  const count = f.calls.length; await assert.rejects(read()); assert.equal(f.calls.length, count);
});
// BOXP-1347: expected values come from the spec note (langfuse-minio-preflight, 保存後の検査と失敗段階の記録).
test('a just-created file without SHA-256 is stored when MD5 matches, and readback still checks SHA-256', async () => {
  const f = fixture('nosha');
  const read = await storeDirect(input, f.request, 0);
  assert.deepEqual(await read(), input);
  const meta = f.calls.find(x => x.method === 'GET' && new URL(x.url).pathname.endsWith('/fixture_1') && !new URL(x.url).searchParams.has('alt'));
  assert.deepEqual(new URL(meta.url).searchParams.get('fields').split(','), ['id', 'name', 'size', 'shared', 'trashed', 'md5Checksum', 'sha256Checksum']);
});
test('each failure carries only a fixed stage and the HTTP status number', async () => {
  const expected = {
    free: ['quota', 200], used: ['quota', 200], root: ['root', 200], missing: ['quota', 404], quota: ['quota', 200],
    session: ['session', 200], range: ['chunk', 308], sha: ['meta', 200], public: ['meta', 200], md5: ['meta', 200],
    nomd5: ['meta', 200], throw: ['root', 'none'], redirect: ['root', 307], start403: ['start', 403],
  };
  for (const [fault, [stage, status]] of Object.entries(expected)) {
    const f = fixture(fault);
    const error = await storeDirect(input, f.request, 0).then(() => null, e => e);
    assert.ok(error instanceof Error, fault);
    assert.equal(error.message, 'transfer rejected', fault);
    assert.deepEqual({stage: error.stage, status: error.status}, {stage, status}, fault);
    // Only a session failure also names the Location part (BOXP-1347 構造照合 決まり3).
    assert.deepEqual(Object.keys(error).sort(), fault === 'session' ? ['part', 'stage', 'status'] : ['stage', 'status'], fault);
    if (fault === 'session') assert.equal(error.part, 'origin');
    if (fault === 'start403') assert.equal(f.calls.filter(x => x.method === 'PUT').length, 0);
  }
  const f = fixture('download'); const read = await storeDirect(input, f.request, 0);
  const error = await read().then(() => null, e => e);
  assert.deepEqual({message: error.message, stage: error.stage, status: error.status}, {message: 'transfer rejected', stage: 'readback', status: 206});
  const bad = await storeDirect(Buffer.alloc(100), fixture().request, 0).then(() => null, e => e);
  assert.deepEqual({stage: bad.stage, status: bad.status}, {stage: 'input', status: 'none'});
});
