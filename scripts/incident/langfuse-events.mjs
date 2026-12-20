// BOXP-1285. No credentials, transport or logging here. The caller supplies a
// deadline-bound, no-retry ListObjectsV2/GetObject adapter with scoped STS.
import { createHash } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { maxBody, maxHeader, maxObjects } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

const bucket = 'langfuse', prefix = 'events/';
const digest = data => createHash('sha256').update(data).digest('hex');
const text = value => typeof value === 'string' && !/[\x00-\x1f\x7f]/.test(value);
function check(ok) {
  if (!ok) throw Error('invalid event archive');
}

function validateIndex(objects) {
  check(Array.isArray(objects) && objects.length > 0 && objects.length <= maxObjects);
  let size = 0;
  const keys = new Set();
  for (const { Key, Size, ETag, LastModified } of objects) {
    check(text(Key) && Key.startsWith(prefix) && Key.length > prefix.length &&
      Buffer.byteLength(Key) <= 1024 && !keys.has(Key) && !Key.split('/').some(x => x === '.' || x === '..'));
    keys.add(Key);
    check(Number.isSafeInteger(Size) && Size >= 0);
    size += Size;
    check(size <= maxBody && text(ETag) && /^"[^"]+"$/.test(ETag) &&
      Number.isSafeInteger(LastModified) && LastModified >= 0);
  }
  return size;
}

function validateAttributes({ ContentType, Metadata }) {
  check(text(ContentType) && ContentType.length > 0 && Metadata && typeof Metadata === 'object' &&
    !Array.isArray(Metadata) && Object.entries(Metadata).every(([k, v]) => text(k) && text(v)));
}

function selectAudited(objects, audited) {
  const newest = Math.max(...[...audited.values()].map(row => row.LastModified));
  const selected = objects.filter(({ Key, Size, ETag, LastModified }) => {
    const row = audited.get(Key);
    if (row) check(row.Size === Size && row.ETag === ETag && row.LastModified === LastModified);
    // The audit listed everything, so only a later arrival can be unknown.
    else check(LastModified > newest - 60000);
    return row;
  });
  check(selected.length === audited.size);
  return selected;
}

// With an audited index the listing may also hold objects that arrived later.
// They are left out, so the archive is exactly the audited set.
async function listing(client, audited) {
  const cap = audited ? 2 * maxObjects : maxObjects;
  const objects = [], seen = new Set();
  const input = { Bucket: bucket, Prefix: prefix };
  for (;;) {
    const page = await client.list({ ...input });
    check(Array.isArray(page.Contents) && page.Contents.length > 0 &&
      page.Contents.length <= cap - objects.length);
    for (const { Key, Size, ETag, LastModified } of page.Contents)
      objects.push({ Key, Size, ETag, LastModified: LastModified.getTime() });
    const token = page.NextContinuationToken;
    if (page.IsTruncated === false) {
      check(!token);
      const selected = audited ? selectAudited(objects, audited) : objects;
      validateIndex(selected);
      return selected;
    }
    check(page.IsTruncated === true && text(token) && token.length && !seen.has(token));
    seen.add(token);
    input.ContinuationToken = token;
  }
}

function validateResponse(object, response) {
  const { ETag, LastModified, ContentLength, ContentType, Metadata } = response;
  // MinIO lists milliseconds but sends HTTP Last-Modified at whole seconds.
  const modified = LastModified.getTime();
  check(ETag === object.ETag &&
    (modified === object.LastModified || modified === Math.floor(object.LastModified / 1000) * 1000) &&
    ContentLength === object.Size);
  validateAttributes(response);
  check(['ContentEncoding', 'CacheControl', 'ContentDisposition', 'ContentLanguage',
    'Expires', 'ExpiresString', 'WebsiteRedirectLocation'].every(key => response[key] == null) &&
    (response.TagCount == null || response.TagCount === 0));
}

// Feed the chunks already being scanned. Keep this evidence in-process only.
export function auditRow({ Key, Size, ETag, LastModified }, response) {
  const object = { Key, Size, ETag, LastModified: LastModified.getTime() };
  validateIndex([object]);
  validateResponse(object, response);
  const { ContentType, Metadata } = response;
  const hash = createHash('sha256');
  let bytes = 0;
  return {
    update(chunk) {
      check(chunk instanceof Uint8Array && chunk.length <= Size - bytes);
      hash.update(chunk);
      bytes += chunk.length;
    },
    finish() {
      check(bytes === Size);
      return { ...object, ContentType, Metadata: { ...Metadata }, sha256: hash.digest('hex') };
    },
  };
}

export function auditIndex(rows, count) {
  check(Array.isArray(rows) && rows.length === count);
  validateIndex(rows);
  for (const row of rows) {
    check(isDeepStrictEqual(Object.keys(row).sort(),
      ['ContentType', 'ETag', 'Key', 'LastModified', 'Metadata', 'Size', 'sha256']));
    validateAttributes(row);
    check(typeof row.sha256 === 'string' && /^[a-f0-9]{64}$/.test(row.sha256));
  }
  check(Buffer.byteLength(JSON.stringify({ version: 1, objects: rows })) <= maxHeader);
  return new Map(structuredClone(rows).map(row => [row.Key, row]));
}

async function readObject(client, object, target) {
  const response = await client.get({ Bucket: bucket, Key: object.Key, IfMatch: object.ETag });
  const { Body, ContentType, Metadata } = response;
  try {
    validateResponse(object, response);
    let offset = 0;
    for await (const chunk of Body) {
      check(chunk instanceof Uint8Array && chunk.length <= target.length - offset);
      target.set(chunk, offset);
      offset += chunk.length;
    }
    check(offset === target.length);
    return { ...object, ContentType, Metadata, sha256: digest(target) };
  } finally {
    Body?.destroy?.();
  }
}

export async function captureEvents(client, audited) {
  let whole, captured = false;
  try {
    const before = await listing(client, audited);
    // One allocation. The header length is known last, so it ends where bodies start.
    const start = 4 + maxHeader;
    whole = Buffer.alloc(start + validateIndex(before));
    let offset = start, headerBytes = 0;
    const objects = [];
    for (const object of before) {
      const row = await readObject(client, object, whole.subarray(offset, offset + object.Size));
      if (audited !== undefined) check(isDeepStrictEqual(row, audited.get(row.Key)));
      headerBytes += Buffer.byteLength(JSON.stringify(row));
      check(headerBytes <= maxHeader);
      objects.push(row);
      offset += object.Size;
    }
    check(isDeepStrictEqual(before, await listing(client, audited)));
    const header = Buffer.from(JSON.stringify({ version: 1, objects }));
    check(header.length <= maxHeader);
    header.copy(whole, start - header.length);
    const archive = whole.subarray(start - header.length - 4);
    archive.writeUInt32BE(header.length);
    captured = true;
    return archive;
  } catch {
    throw Error('event capture failed');
  } finally {
    if (!captured) whole?.fill(0);
  }
}

// Authenticate the whole stream against the original digest before calling.
// Body views share the input buffer. Wipe it after the isolated comparison.
export function decodeEvents(archive) {
  try {
    check(Buffer.isBuffer(archive) && archive.length >= 4);
    let offset = 4 + archive.readUInt32BE();
    check(offset <= maxHeader + 4 && offset <= archive.length);
    const { version, objects } = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(archive.subarray(4, offset)));
    check(version === 1 && validateIndex(objects) === archive.length - offset);
    return objects.map(row => {
      validateAttributes(row);
      const { Key, Size, ContentType, Metadata } = row;
      const Body = archive.subarray(offset, offset + Size);
      offset += Size;
      check(digest(Body) === row.sha256);
      return { Key, ContentType, Metadata, Body };
    });
  } catch {
    throw Error('invalid event archive');
  }
}

// Only a separate, network-isolated MinIO adapter may be passed here.
// Never retry a partial restore. Discard the entire isolated instance.
export async function restoreEvents(archive, isolated) {
  try {
    const rows = decodeEvents(archive);
    const page = await isolated.list({ Bucket: bucket });
    check(page.IsTruncated === false && !page.NextContinuationToken &&
      (page.Contents === undefined ? page.KeyCount === 0 : Array.isArray(page.Contents) && !page.Contents.length));
    for (const row of rows)
      await isolated.put({ Bucket: bucket, IfNoneMatch: '*', ...row });
  } catch {
    throw Error('isolated restore failed');
  }
}

export async function compareEvents(archive, isolated) {
  let copy;
  try {
    const expected = decodeEvents(archive);
    copy = await captureEvents({
      list: ({ Prefix, ...input }) => isolated.list(input),
      get: input => isolated.get(input),
    });
    const actual = decodeEvents(copy);
    check(isDeepStrictEqual(expected, actual));
  } catch {
    throw Error('isolated comparison failed');
  } finally {
    copy?.fill(0);
  }
}
