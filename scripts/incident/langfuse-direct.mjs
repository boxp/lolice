import { createHash, randomBytes } from 'node:crypto';
import { maxSealed } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

const base = 'https://www.googleapis.com';
const width = 8 * 1024 * 1024;
// Account-wide usage bounds the protected repositories without listing them.
// Cover all three broker slots at their maximum size and its 2 GiB reserve.
const margin = (3n * 50n + 2n) * 1024n ** 3n;
// BOXP-1347: a failure names only one fixed stage and the last HTTP status number.
// Never bodies, headers, IDs, URLs, credentials or exception text.
const stages = new Set(['token', 'root', 'quota', 'start', 'session', 'chunk', 'complete', 'meta', 'readback', 'delete', 'gone', 'input']);
const track = () => ({ stage: 'input', status: 'none' });
// Only for a session failure: which fixed part of the Location did not match.
const parts = new Set(['form', 'origin', 'path', 'type', 'id', 'extra']);
const partOf = at => at?.stage === 'session' && parts.has(at.part) ? { part: at.part } : {};
const rejected = at => Object.assign(new Error('transfer rejected'), {
  stage: stages.has(at?.stage) ? at.stage : 'input', status: Number.isInteger(at?.status) ? at.status : 'none', ...partOf(at) });
const reject = () => { throw new Error('transfer rejected'); };
const check = ok => { if (!ok) reject(); };
const hash = (bytes, algorithm = 'sha256') => createHash(algorithm).update(bytes).digest('hex');
const idPattern = /^[A-Za-z0-9_-]+$/;

const caller = (request, at = track()) => async (method, url, headers = {}, body = Buffer.alloc(0), maxBytes = 65536) => {
  at.status = 'none';
  let r;
  try { r = await request({method, url, headers, body, maxBytes}); } catch (error) {
    if (Number.isInteger(error?.status)) at.status = error.status;
    throw error;
  }
  if (Number.isInteger(r?.status)) at.status = r.status;
  check(r && Number.isInteger(r.status) && r.headers && Buffer.isBuffer(r.body) && r.body.length <= maxBytes);
  return r;
};
const json = r => { check(r.status === 200); return JSON.parse(r.body.toString('utf8')); };

// Metadata reads only. Returns the quota check so the store can repeat it.
async function inspect(call, size, extraReservedBytes, at = track()) {
  at.stage = 'root';
  const answer = await call('GET', `${base}/drive/v3/files/root?fields=mimeType%2Cshared%2Ctrashed`);
  // The drive.file scope may not read the root (404). The created file's own
  // sharing is always checked in storeDirect before it counts as stored.
  if (answer.status !== 404) {
    const root = json(answer);
    check(root?.mimeType === 'application/vnd.google-apps.folder' && root.shared === false && root.trashed === false);
  }
  const quota = async () => {
    at.stage = 'quota';
    const q = json(await call('GET', `${base}/drive/v3/about?fields=storageQuota`))?.storageQuota;
    check(typeof q?.limit === 'string' && /^\d+$/.test(q.limit) && typeof q.usage === 'string' && /^\d+$/.test(q.usage));
    const limit = BigInt(q.limit), usage = BigInt(q.usage);
    const projected = usage + BigInt(extraReservedBytes) + margin + BigInt(size);
    check(projected <= 1_800_000_000_000n && limit - projected >= 4_000_000_000_000n);
  };
  await quota();
  return quota;
}

// Before the store listens, so a refusal cannot cost the one-time permit.
export async function inspectDrive(request) {
  try {
    check(typeof request === 'function');
    await inspect(caller(request), maxSealed, 0);
  } catch { reject(); }
}

// BOXP-1347: the resumable session URL is checked by structure, not one fixed string.
// The sender still pins the origin, so this adds no destination. Returns the PUT URL.
const unreserved = /^[A-Za-z0-9._~-]*$/;
function sessionURL(location, at) {
  const fail = part => { at.part = part; reject(); };
  let u;
  try { u = new URL(location); } catch { fail('form'); }
  if (u.protocol !== 'https:' || u.origin !== base || u.port || u.username || u.password || u.hash) fail('origin');
  if (u.pathname !== '/upload/drive/v3/files') fail('path');
  const p = u.searchParams, type = p.getAll('uploadType'), id = p.getAll('upload_id');
  if (type.length !== 1 || type[0] !== 'resumable') fail('type');
  if (id.length !== 1 || !id[0] || id[0].length > 4096 || !unreserved.test(id[0])) fail('id');
  const seen = new Set();
  for (const [name, value] of p) {
    if (name === 'uploadType' || name === 'upload_id') continue;
    if (!/^[A-Za-z][A-Za-z0-9_]{0,63}$/.test(name) || seen.has(name) || value.length > 1024 || !unreserved.test(value)) fail('extra');
    seen.add(name);
  }
  return `${base}/upload/drive/v3/files${u.search}`;
}

// One new file by fixed name, no parent. Returns its metadata URL once Drive's
// own size, sharing and MD5 (and SHA-256 when present) match the local bytes.
async function upload(call, at, data, name, onCreated = () => {}) {
  const size = data.length, sha = hash(data);
  at.stage = 'start';
  const start = await call('POST', `${base}/upload/drive/v3/files?uploadType=resumable`, {
    'content-type': 'application/json; charset=UTF-8', 'x-upload-content-type': 'application/octet-stream', 'x-upload-content-length': String(size),
  }, Buffer.from(JSON.stringify({name, mimeType: 'application/octet-stream'})));
  check(start.status === 200 && typeof start.headers.location === 'string');
  at.stage = 'session';
  const location = sessionURL(start.headers.location, at);
  let id;
  for (let a = 0; a < size; a += width) {
    const end = Math.min(size, a + width), z = end - 1;
    at.stage = end < size ? 'chunk' : 'complete';
    const r = await call('PUT', location, {'content-type': 'application/octet-stream', 'content-length': String(end - a), 'content-range': `bytes ${a}-${z}/${size}`}, data.subarray(a, end));
    if (end < size) check(r.status === 308 && r.headers.range === `bytes=0-${z}`);
    else { const result = json(r.status === 201 ? {...r, status: 200} : r); id = result?.id; check(typeof id === 'string' && id !== 'root' && idPattern.test(id)); }
  }
  onCreated(id);
  const file = `${base}/drive/v3/files/${id}`;
  at.stage = 'meta';
  const meta = json(await call('GET', `${file}?fields=id%2Cname%2Csize%2Cshared%2Ctrashed%2Cmd5Checksum%2Csha256Checksum`));
  // Drive may not have SHA-256 yet for a just-created file (BOXP-1347). MD5 is always
  // present for binary content; the readback always checks the full SHA-256.
  check(meta?.id === id && meta.name === name && meta.size === String(size) && meta.shared === false && meta.trashed === false &&
    meta.md5Checksum === hash(data, 'md5') && (meta.sha256Checksum === undefined || meta.sha256Checksum === sha));
  return file;
}

async function readAll(call, at, file, size, sha) {
  at.stage = 'readback';
  const chunks = [];
  for (let a = 0; a < size; a += width) {
    const z = Math.min(size, a + width) - 1;
    const r = await call('GET', `${file}?alt=media`, {range: `bytes=${a}-${z}`}, Buffer.alloc(0), z - a + 1);
    check(r.status === 206 && r.headers['content-range'] === `bytes ${a}-${z}/${size}` && r.body.length === z - a + 1);
    chunks.push(r.body);
  }
  const result = Buffer.concat(chunks, size); check(hash(result) === sha); return result;
}

export async function storeDirect(bytes, request, extraReservedBytes) {
  const at = track();
  try {
    check(Buffer.isBuffer(bytes) && bytes.length > 68 && bytes.length <= maxSealed && bytes.subarray(0, 8).equals(Buffer.from('LFSEAL01')));
    check(typeof request === 'function' && Number.isSafeInteger(extraReservedBytes) && extraReservedBytes >= 0 && bytes.length <= 50 * 1024 ** 3);
    // Own the data throughout the asynchronous transfer.
    const data = Buffer.from(bytes), size = data.length, sha = hash(data);
    const call = caller(request, at);
    const quota = await inspect(call, size, extraReservedBytes, at);
    await quota();
    const file = await upload(call, at, data, 'BOXP-1285.bin');
    let used = false;
    return async () => {
      const back = track(); back.stage = 'readback';
      try {
        check(!used); used = true;
        return await readAll(caller(request, back), back, file, size, sha);
      } catch { throw rejected(back); }
    };
  } catch { throw rejected(at); }
}

// BOXP-1347 write rehearsal: fixed synthetic content, unrelated to any data or key.
const rehearsalHeader = Buffer.from('LFREHR01'), rehearsalSize = 4096;
export const rehearsalBytes = () => Buffer.concat([rehearsalHeader, randomBytes(rehearsalSize - rehearsalHeader.length)]);

// The real store's path on a 4096-byte synthetic file, then DELETE of the ID it
// returned and a 404 for that ID. No listing, search or other ID. After an ID is
// received, any failure tries that one DELETE once; nothing is retried.
export async function rehearseDrive(bytes, request) {
  const at = track();
  let file, deleted = false;
  try {
    check(Buffer.isBuffer(bytes) && bytes.length === rehearsalSize && bytes.subarray(0, 8).equals(rehearsalHeader));
    check(typeof request === 'function');
    const data = Buffer.from(bytes), call = caller(request, at);
    const quota = await inspect(call, data.length, 0, at);
    await quota();
    await upload(call, at, data, 'BOXP-1347-rehearsal.bin', id => { file = `${base}/drive/v3/files/${id}`; });
    await readAll(call, at, file, data.length, hash(data));
    at.stage = 'delete';
    check((await call('DELETE', file)).status === 204);
    deleted = 'unknown';
    at.stage = 'gone';
    check((await call('GET', `${file}?fields=id`)).status === 404);
    deleted = true;
  } catch {
    const failed = Object.assign(new Error('rehearsal rejected'), {
      stage: stages.has(at.stage) ? at.stage : 'input', status: Number.isInteger(at.status) ? at.status : 'none', ...partOf(at),
      // The final PUT may have created the file even when no ID came back (spec 決まり6).
      created: file !== undefined ? true : at.stage === 'complete' ? 'unknown' : false, deleted });
    if (file !== undefined && failed.stage !== 'delete' && failed.stage !== 'gone') {
      try { failed.deleted = (await caller(request, track())('DELETE', file)).status === 204; } catch { failed.deleted = false; }
    }
    throw failed;
  }
}
