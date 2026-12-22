// BOXP-1347: expected values come from the spec note
// (langfuse-minio-preflight, 実Driveへの書込み予行), not from the implementation.
import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { rehearsalBytes, rehearseDrive } from '../../../scripts/incident/langfuse-direct.mjs';

const input = Buffer.concat([Buffer.from('LFREHR01'), randomBytes(4088)]);
const name = 'BOXP-1347-rehearsal.bin';
const id = 'rehearsal_1';

function fixture(fault = '') {
  const calls = [];
  let stored = null, deleted = false;
  const request = async req => {
    calls.push(req);
    assert.ok(Buffer.isBuffer(req.body));
    const u = new URL(req.url);
    const json = value => ({status: 200, headers: {}, body: Buffer.from(JSON.stringify(value))});
    const empty = status => ({status, headers: {}, body: Buffer.alloc(0)});
    if (u.pathname.endsWith('/root')) return {status: 404, headers: {}, body: Buffer.from('{}')};
    if (u.pathname.endsWith('/about')) return json({storageQuota: {limit: '6000000000000', usage: '1'}});
    if (req.method === 'POST') {
      if (fault === 'start403') return empty(403);
      assert.equal(JSON.parse(req.body).name, name);
      return {status: 200, headers: {location: 'https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=r'}, body: Buffer.alloc(0)};
    }
    if (req.method === 'PUT') {
      if (fault === 'putCut') throw new Error('socket closed');
      if (fault === 'put500') throw Object.assign(new Error('Drive request failed'), {status: 500});
      stored = Buffer.from(req.body);
      return {...json({id}), status: 201};
    }
    if (req.method === 'DELETE') {
      assert.equal(u.pathname, '/drive/v3/files/' + id);
      if (fault === 'delete403') return empty(403);
      deleted = true;
      return empty(204);
    }
    if (u.pathname !== '/drive/v3/files/' + id) return empty(404);
    if (deleted) return fault === 'lingers' ? json({id}) : {status: 404, headers: {}, body: Buffer.from('{}')};
    if (!u.searchParams.has('alt')) {
      const meta = {id, name, size: String(stored.length), shared: false, trashed: false,
        md5Checksum: fault === 'md5' ? 'bad' : createHash('md5').update(stored).digest('hex')};
      return json(meta);
    }
    const [a, z] = req.headers.range.slice(6).split('-').map(Number);
    return {status: 206, headers: {'content-range': `bytes ${a}-${z}/${stored.length}`},
      body: fault === 'download' ? Buffer.alloc(z - a + 1) : stored.subarray(a, z + 1)};
  };
  return {calls, request, get deleted() { return deleted; }};
}

const outcome = async f => {
  try { await rehearseDrive(input, f.request); return 'ok'; } catch (error) {
    assert.equal(error.message, 'rehearsal rejected');
    assert.deepEqual(Object.keys(error).sort(), ['created', 'deleted', 'stage', 'status']);
    return {stage: error.stage, status: error.status, created: error.created, deleted: error.deleted};
  }
};
const methods = f => f.calls.map(c => c.method);

test('rehearsal bytes are 4096 bytes with the fixed header and fresh random content', () => {
  const a = rehearsalBytes(), b = rehearsalBytes();
  assert.equal(a.length, 4096);
  assert.ok(a.subarray(0, 8).equals(Buffer.from('LFREHR01')));
  assert.ok(!a.equals(b));
});

test('example 1: write, check, read back, delete that ID, confirm 404', async () => {
  const f = fixture();
  assert.equal(await outcome(f), 'ok');
  assert.ok(f.deleted);
  assert.equal(methods(f).filter(m => m === 'POST').length, 1);
  assert.equal(methods(f).filter(m => m === 'PUT').length, 1);
  assert.equal(methods(f).filter(m => m === 'DELETE').length, 1);
  const last = f.calls.at(-1);
  assert.equal(last.method, 'GET');
  assert.equal(new URL(last.url).pathname, '/drive/v3/files/' + id);
  // No listing or search, only the created ID.
  for (const c of f.calls) {
    const u = new URL(c.url);
    assert.ok(!u.searchParams.has('q'));
    assert.ok(!(u.pathname === '/drive/v3/files' && c.method === 'GET'));
  }
});

test('example 2: start refused, nothing created and nothing deleted', async () => {
  const f = fixture('start403');
  assert.deepEqual(await outcome(f), {stage: 'start', status: 403, created: false, deleted: false});
  assert.equal(methods(f).filter(m => m === 'PUT' || m === 'DELETE').length, 0);
});

test('example 3: metadata mismatch deletes only the created ID once', async () => {
  const f = fixture('md5');
  assert.deepEqual(await outcome(f), {stage: 'meta', status: 200, created: true, deleted: true});
  assert.equal(methods(f).filter(m => m === 'DELETE').length, 1);
});

test('readback mismatch also deletes the created ID once', async () => {
  const f = fixture('download');
  assert.deepEqual(await outcome(f), {stage: 'readback', status: 206, created: true, deleted: true});
  assert.equal(methods(f).filter(m => m === 'DELETE').length, 1);
});

test('example 4: delete refused is reported and not retried', async () => {
  const f = fixture('delete403');
  assert.deepEqual(await outcome(f), {stage: 'delete', status: 403, created: true, deleted: false});
  assert.equal(methods(f).filter(m => m === 'DELETE').length, 1);
});

test('example 5: file still visible after delete is unknown', async () => {
  const f = fixture('lingers');
  assert.deepEqual(await outcome(f), {stage: 'gone', status: 200, created: true, deleted: 'unknown'});
  assert.equal(methods(f).filter(m => m === 'DELETE').length, 1);
});

test('only the fixed 4096-byte synthetic input is accepted', async () => {
  for (const bad of [Buffer.alloc(4096), Buffer.concat([Buffer.from('LFSEAL01'), randomBytes(4088)]),
    Buffer.concat([Buffer.from('LFREHR01'), randomBytes(5000)]), 'LFREHR01']) {
    const f = fixture();
    const error = await rehearseDrive(bad, f.request).then(() => null, e => e);
    assert.deepEqual({stage: error.stage, created: error.created, deleted: error.deleted}, {stage: 'input', created: false, deleted: false});
    assert.equal(f.calls.length, 0);
  }
});

// 追補 決まり6: the final PUT was sent but no ID came back, so the file may exist.
test('example 6: final PUT cut off is created=unknown and nothing is deleted', async () => {
  const f = fixture('putCut');
  assert.deepEqual(await outcome(f), {stage: 'complete', status: 'none', created: 'unknown', deleted: false});
  assert.equal(methods(f).filter(m => m === 'DELETE').length, 0);
});

test('example 7: final PUT answered 500 is created=unknown and nothing is deleted', async () => {
  const f = fixture('put500');
  assert.deepEqual(await outcome(f), {stage: 'complete', status: 500, created: 'unknown', deleted: false});
  assert.equal(methods(f).filter(m => m === 'DELETE').length, 0);
});

// 追補 決まり7: the publication wait covers 14 serial Drive requests at their limit, plus one.
test('publication waits longer than the worst serial Drive requests before it', async () => {
  const { driveRequestMs, publicWaitMs } = await import('../../../argoproj/langfuse/files/langfuse-limits.mjs');
  assert.equal(driveRequestMs, 60000);
  assert.equal(publicWaitMs, 900000);
  assert.ok(publicWaitMs > 14 * driveRequestMs);
});
