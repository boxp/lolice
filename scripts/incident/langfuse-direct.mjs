import { createHash } from 'node:crypto';
import { maxSealed } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

const base = 'https://www.googleapis.com';
const width = 8 * 1024 * 1024;
// Account-wide usage bounds the protected repositories without listing them.
// Cover all three broker slots at their maximum size and its 2 GiB reserve.
const margin = (3n * 50n + 2n) * 1024n ** 3n;
const reject = () => { throw new Error('transfer rejected'); };
const check = ok => { if (!ok) reject(); };
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
const idPattern = /^[A-Za-z0-9_-]+$/;

const caller = request => async (method, url, headers = {}, body = Buffer.alloc(0), maxBytes = 65536) => {
  const r = await request({method, url, headers, body, maxBytes});
  check(r && Number.isInteger(r.status) && r.headers && Buffer.isBuffer(r.body) && r.body.length <= maxBytes);
  return r;
};
const json = r => { check(r.status === 200); return JSON.parse(r.body.toString('utf8')); };

// Metadata reads only. Returns the quota check so the store can repeat it.
async function inspect(call, size, extraReservedBytes) {
  const answer = await call('GET', `${base}/drive/v3/files/root?fields=mimeType%2Cshared%2Ctrashed`);
  // The drive.file scope may not read the root (404). The created file's own
  // sharing is always checked in storeDirect before it counts as stored.
  if (answer.status !== 404) {
    const root = json(answer);
    check(root?.mimeType === 'application/vnd.google-apps.folder' && root.shared === false && root.trashed === false);
  }
  const quota = async () => {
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

export async function storeDirect(bytes, request, extraReservedBytes) {
  try {
    check(Buffer.isBuffer(bytes) && bytes.length > 68 && bytes.length <= maxSealed && bytes.subarray(0, 8).equals(Buffer.from('LFSEAL01')));
    check(typeof request === 'function' && Number.isSafeInteger(extraReservedBytes) && extraReservedBytes >= 0 && bytes.length <= 50 * 1024 ** 3);
    // Own the data throughout the asynchronous transfer.
    const data = Buffer.from(bytes), size = data.length, sha = hash(data);
    const call = caller(request);
    const quota = await inspect(call, size, extraReservedBytes);
    await quota();
    const start = await call('POST', `${base}/upload/drive/v3/files?uploadType=resumable`, {
      'content-type': 'application/json; charset=UTF-8', 'x-upload-content-type': 'application/octet-stream', 'x-upload-content-length': String(size),
    }, Buffer.from(JSON.stringify({name: 'BOXP-1285.bin', mimeType: 'application/octet-stream'})));
    check(start.status === 200 && typeof start.headers.location === 'string');
    const location = start.headers.location;
    check(/^https:\/\/www\.googleapis\.com\/upload\/drive\/v3\/files\?uploadType=resumable&upload_id=[A-Za-z0-9_-]+$/.test(location));
    let id;
    for (let a = 0; a < size; a += width) {
      const end = Math.min(size, a + width), z = end - 1;
      const r = await call('PUT', location, {'content-type': 'application/octet-stream', 'content-length': String(end - a), 'content-range': `bytes ${a}-${z}/${size}`}, data.subarray(a, end));
      if (end < size) check(r.status === 308 && r.headers.range === `bytes=0-${z}`);
      else { const result = json(r.status === 201 ? {...r, status: 200} : r); id = result?.id; check(typeof id === 'string' && id !== 'root' && idPattern.test(id)); }
    }
    const file = `${base}/drive/v3/files/${id}`;
    const meta = json(await call('GET', `${file}?fields=id%2Cname%2Csize%2Cshared%2Ctrashed%2Csha256Checksum`));
    check(meta?.id === id && meta.name === 'BOXP-1285.bin' && meta.size === String(size) && meta.shared === false && meta.trashed === false && meta.sha256Checksum === sha);
    let used = false;
    return async () => {
      try {
        check(!used); used = true;
        const chunks = [];
        for (let a = 0; a < size; a += width) {
          const z = Math.min(size, a + width) - 1;
          const r = await call('GET', `${file}?alt=media`, {range: `bytes=${a}-${z}`}, Buffer.alloc(0), z - a + 1);
          check(r.status === 206 && r.headers['content-range'] === `bytes ${a}-${z}/${size}` && r.body.length === z - a + 1);
          chunks.push(r.body);
        }
        const result = Buffer.concat(chunks, size); check(hash(result) === sha); return result;
      } catch { reject(); }
    };
  } catch { reject(); }
}
