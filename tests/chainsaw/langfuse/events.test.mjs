import test from 'node:test';
import assert from 'node:assert/strict';
import { captureEvents, decodeEvents } from '../../../scripts/incident/langfuse-events.mjs';

const item = n => ({ Key: 'events/private-' + n, Size: 1, ETag: '"' + n + '"', LastModified: new Date(1000) });
function source(change = () => {}) {
  let page = 0;
  const calls = [];
  return {
    calls,
    async list(input) {
      calls.push(input);
      const result = { Contents: [item(page % 2)], IsTruncated: page % 2 === 0 };
      if (result.IsTruncated) result.NextContinuationToken = 'next';
      change(result, page++);
      return result;
    },
    async get(input) {
      calls.push(input);
      const n = Number(input.Key.at(-1));
      const { ETag, LastModified } = item(n);
      const result = { ETag, LastModified, ContentLength: 1, ContentType: 'application/json',
        Metadata: { custom: 'value' }, Body: [Buffer.from([n])] };
      change(result, 'get');
      return result;
    },
  };
}

test('two complete listings around conditional reads, binary and metadata round trip', async () => {
  const client = source();
  const entries = decodeEvents(await captureEvents(client));
  const listing = [{ Bucket: 'langfuse', Prefix: 'events/' },
    { Bucket: 'langfuse', Prefix: 'events/', ContinuationToken: 'next' }];
  assert.deepEqual(client.calls, [...listing, ...[0, 1].map(n =>
    ({ Bucket: 'langfuse', Key: item(n).Key, IfMatch: item(n).ETag })), ...listing]);
  for (const [n, entry] of entries.entries()) {
    assert.deepEqual(entry.Body, Buffer.from([n]));
    assert.equal(entry.Key, item(n).Key);
    assert.equal(entry.ContentType, 'application/json');
    assert.deepEqual(entry.Metadata, { custom: 'value' });
  }
  assert.equal(entries.length, 2);
});

for (const [name, page, patch] of [
  ['outside', 0, { Contents: [{ ...item(0), Key: 'elsewhere' }] }],
  ['empty', 0, { Contents: [], IsTruncated: false, NextContinuationToken: undefined }],
  ['duplicate', 1, { Contents: [item(0)] }],
  ['token missing', 0, { NextContinuationToken: undefined }],
  ['token cycle', 1, { IsTruncated: true, NextContinuationToken: 'next' }],
  ['oversize', 0, { Contents: [{ ...item(0), Size: 32 * 1024 ** 2 }] }],
  ['count overflow', 0, { Contents: Array.from({ length: 201 }, (_, i) => item(i)) }],
  ['changed ETag', 2, { Contents: [{ ...item(0), ETag: '"other"' }] }],
  ['changed date', 3, { Contents: [{ ...item(1), LastModified: new Date(2000) }] }],
  ['addition', 3, { Contents: [item(1), item(2)] }],
  ['missing', 3, { Contents: [] }],
  ['wrong object', 'get', { ETag: '"other"' }],
  ['short', 'get', { Body: [] }],
  ['long', 'get', { Body: [Buffer.alloc(2)] }],
  ['metadata overflow', 'get', { Metadata: { a: 'x'.repeat(1024 ** 2) } }],
]) test('reject ' + name, async () => {
  const client = source((result, index) => { if (index === page) Object.assign(result, patch); });
  await assert.rejects(captureEvents(client), /^Error: event capture failed$/);
  if (name === 'oversize') assert.ok(client.calls.every(call => !call.Key));
});

for (const [attribute, value] of Object.entries({
  ContentEncoding: 'gzip', CacheControl: 'no-cache', ContentDisposition: 'attachment',
  ContentLanguage: 'en', Expires: new Date(1000), ExpiresString: 'Thu, 01 Jan 1970 00:00:01 GMT',
  WebsiteRedirectLocation: '/other', TagCount: 1,
})) test('reject unsupported GET attribute ' + attribute + ' and destroy body', async () => {
  let destroyed = false;
  const client = source((result, index) => {
    if (index === 'get') {
      result[attribute] = value;
      result.Body = { async *[Symbol.asyncIterator]() { yield Buffer.from([0]); },
        destroy() { destroyed = true; } };
    }
  });
  await assert.rejects(captureEvents(client), /^Error: event capture failed$/);
  assert.equal(destroyed, true);
});

test('accept GET with zero tags', async () => {
  const client = source((result, index) => { if (index === 'get') result.TagCount = 0; });
  assert.equal(decodeEvents(await captureEvents(client)).length, 2);
});

test('SDK errors are private', async () => {
  await assert.rejects(captureEvents(source(() => { throw Error('private'); })), /^Error: event capture failed$/);
});

test('restore rejects malformed, truncated, appended and altered data before use', async () => {
  const data = await captureEvents(source());
  const end = 4 + data.readUInt32BE();
  const altered = Buffer.from(data);
  altered[altered.length - 1] ^= 1;
  for (const bad of [data.subarray(0, 3), data.subarray(0, -1), Buffer.concat([data, Buffer.alloc(1)]), altered])
    assert.throws(() => decodeEvents(bad), /^Error: invalid event archive$/);
  for (const patch of [{ Key: item(0).Key }, { Key: 'other' }, { Size: 0 }, { Metadata: { x: 123 } }]) {
    const manifest = JSON.parse(data.subarray(4, end));
    Object.assign(manifest.objects[1], patch);
    const json = Buffer.from(JSON.stringify(manifest));
    const bad = Buffer.concat([Buffer.alloc(4), json, data.subarray(end)]);
    bad.writeUInt32BE(json.length);
    assert.throws(() => decodeEvents(bad), /^Error: invalid event archive$/);
  }
});

test('HTTP GET has second precision while listings retain milliseconds', async () => {
  const sample = (get, after) => source((result, index) => {
    if (index === 'get') result.LastModified = new Date(get);
    else result.Contents[0].LastModified = new Date(index < 2 ? 1223 : after);
  });
  await captureEvents(sample(1000, 1223));
  await captureEvents(sample(1223, 1223));
  await assert.rejects(captureEvents(sample(2000, 1223)));
  await assert.rejects(captureEvents(sample(1224, 1223)));
  await assert.rejects(captureEvents(sample(1000, 1224)));
});

test('audit scan order may differ, but each key needs exactly one complete witness', async () => {
  const { auditIndex, auditRow } = await import('../../../scripts/incident/langfuse-events.mjs');
  const scan = source();
  const rows = [];
  for (const n of [1, 0]) {
    const response = await scan.get(item(n));
    const witness = auditRow(item(n), response);
    assert.throws(() => witness.finish());
    for (const chunk of response.Body) witness.update(chunk);
    rows.push(witness.finish());
  }
  assert.throws(() => auditIndex([{ ...rows[0], Body: Buffer.of(1) }], 1));
  assert.throws(() => auditIndex([rows[0], rows[0]], 2));
  assert.throws(() => auditIndex([{ ...rows[0], sha256: 'bad' }], 1));
  assert.throws(() => auditIndex([{ ...rows[0], Metadata: { a: 'x'.repeat(1024 ** 2) } }], 1));
  const index = auditIndex(rows, 2);
  rows[0].Metadata.custom = 'later';
  assert.equal(decodeEvents(await captureEvents(source(), index)).length, 2);
});

test('200 objects at exactly 32 MiB from chunked audit through both listings', async () => {
  const { auditIndex, auditRow } = await import('../../../scripts/incident/langfuse-events.mjs');
  const block = Buffer.alloc(128 * 1024, 7);
  const objects = Array.from({ length: 200 }, (_, n) => ({ ...item(n), Size: (n < 56 ? 2 : 1) * block.length }));
  const response = object => ({ ...object, ContentLength: object.Size, Metadata: {}, ContentType: 'application/json',
    Body: object.Size === block.length ? [block] : [block, block] });
  const rows = objects.map(object => {
    const input = response(object);
    const witness = auditRow(object, input);
    for (const chunk of input.Body) witness.update(chunk);
    return witness.finish();
  });
  assert.throws(() => auditIndex([{ ...rows[0], Size: rows[0].Size + 1 }, ...rows.slice(1)], 200));
  const index = auditIndex(rows.reverse(), 200);
  let lists = 0, gets = 0;
  const archive = await captureEvents({
    list({ ContinuationToken = '0' }) {
      lists++;
      const start = Number(ContinuationToken);
      return { Contents: objects.slice(start, start + 50), IsTruncated: start < 150,
        NextContinuationToken: start < 150 ? String(start + 50) : undefined };
    },
    get({ Key }) { gets++; return response(objects.find(o => o.Key === Key)); },
  }, index);
  try {
    assert.deepEqual([lists, gets], [8, 200]);
    assert.equal(decodeEvents(archive).reduce((sum, row) => sum + row.Body.length, 0), 32 * 1024 ** 2);
  } finally { archive.fill(0); }
});
