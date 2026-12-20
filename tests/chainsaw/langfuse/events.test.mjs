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
  ['oversize', 0, { Contents: [{ ...item(0), Size: 96 * 1024 ** 2 }] }],
  ['count overflow', 0, { Contents: Array.from({ length: 501 }, (_, i) => item(i)) }],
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

test('the archive is the audited set: later arrivals stay out, any audited change stops it', async () => {
  const { auditIndex, auditRow } = await import('../../../scripts/incident/langfuse-events.mjs');
  const response = object => ({ ...object, ContentLength: object.Size, Metadata: {}, ContentType: 'application/json',
    Body: [Buffer.alloc(object.Size, 7)] });
  const object = (n, at, extra) => ({ Key: 'events/' + n, Size: 3, ETag: `"${n}"`, LastModified: new Date(at), ...extra });
  const audited = [object(1, 100000), object(2, 200000)];
  const index = auditIndex(audited.map(row => {
    const input = response(row), witness = auditRow(row, input);
    input.Body.forEach(chunk => witness.update(chunk));
    return witness.finish();
  }), 2);
  const run = async (first, second = first) => {
    const pages = [first, second], read = [];
    const archive = await captureEvents({
      list: async () => ({ Contents: pages.shift(), IsTruncated: false }),
      get: async ({ Key }) => { read.push(Key); return response(audited.find(row => row.Key === Key)); },
    }, index);
    assert.deepEqual(read, ['events/1', 'events/2']);
    return decodeEvents(archive).map(row => row.Key);
  };
  for (const pages of [[[...audited, object(3, 200001)]], [audited, [object(3, 300000), ...audited]]])
    assert.deepEqual(await run(...pages), ['events/1', 'events/2']);
  for (const pages of [
    [[audited[0]]], [[audited[0], object(3, 300000)]], [audited, [audited[1]]],
    [[audited[0], object(2, 200000, { ETag: '"other"' })]], [[audited[0], object(2, 200001)]],
    [[...audited, object(0, 140000)]],
    [audited, [audited[0], object(2, 200000, { Size: 4 })]],
  ]) await assert.rejects(run(...pages), /^Error: event capture failed$/);
});

test('500 objects at exactly 96 MiB from chunked audit through both listings', async () => {
  const { auditIndex, auditRow } = await import('../../../scripts/incident/langfuse-events.mjs');
  const block = Buffer.alloc(128 * 1024, 7);
  const objects = Array.from({ length: 500 }, (_, n) => ({ ...item(n), Size: (n < 268 ? 2 : 1) * block.length }));
  const response = object => ({ ...object, ContentLength: object.Size, Metadata: {}, ContentType: 'application/json',
    Body: object.Size === block.length ? [block] : [block, block] });
  const rows = objects.map(object => {
    const input = response(object);
    const witness = auditRow(object, input);
    for (const chunk of input.Body) witness.update(chunk);
    return witness.finish();
  });
  assert.throws(() => auditIndex([{ ...rows[0], Size: rows[0].Size + 1 }, ...rows.slice(1)], 500));
  const index = auditIndex(rows.reverse(), 500);
  let lists = 0, gets = 0;
  const archive = await captureEvents({
    list({ ContinuationToken = '0' }) {
      lists++;
      const start = Number(ContinuationToken);
      return { Contents: objects.slice(start, start + 50), IsTruncated: start < 450,
        NextContinuationToken: start < 450 ? String(start + 50) : undefined };
    },
    get({ Key }) { gets++; return response(objects.find(o => o.Key === Key)); },
  }, index);
  try {
    assert.deepEqual([lists, gets], [20, 500]);
    assert.equal(decodeEvents(archive).reduce((sum, row) => sum + row.Body.length, 0), 96 * 1024 ** 2);
  } finally { archive.fill(0); }
});

import { withArchive } from '../../../scripts/incident/langfuse-handoff.mjs';
import { createHash } from 'node:crypto';

test('pipe validates complete input before starting restore and wipes on failure', async () => {
  const archive = await captureEvents(source());
  const digest = createHash('sha256').update(archive).digest('hex');
  const broken = Buffer.from(archive);
  broken[broken.length - 1] ^= 1;
  let calls = 0;
  for (const data of [archive.subarray(1), Buffer.concat([archive, Buffer.of(1)]), broken]) {
    const chunk = Buffer.from(data);
    await assert.rejects(withArchive([chunk], archive.length, () => calls++, digest));
    assert.ok(chunk.every(b => !b));
  }
  assert.equal(calls, 0);
  let held;
  await assert.rejects(withArchive([archive.subarray(0, 7), archive.subarray(7)], archive.length, bytes => {
    held = bytes;
    assert.equal(decodeEvents(bytes).length, 2);
    throw Error('restore failed');
  }, digest), /restore failed/);
  assert.ok(held.every(b => !b));
  assert.ok(archive.every(b => !b));
});

test('pipe bounds input and clears consumed chunks on stream failure', async () => {
  const extra = Buffer.alloc(8, 42);
  await assert.rejects(withArchive([extra], 4, () => assert.fail('restore called')));
  assert.ok(extra.every(b => !b));
  await assert.rejects(withArchive([], 97 * 1024 ** 2 + 5, () => assert.fail('restore called')));
  const first = Buffer.alloc(4, 42);
  async function* broken() { yield first; throw Error('input failed'); }
  await assert.rejects(withArchive(broken(), 8, () => assert.fail('restore called')), /input failed/);
  assert.ok(first.every(b => !b));
});

test('pipe awaits restore and erases input and assembled archive after success', async () => {
  const archive = await captureEvents(source());
  let held;
  const result = await withArchive([archive], archive.length, async bytes => {
    held = bytes;
    await Promise.resolve();
    assert.equal(decodeEvents(bytes).length, 2);
    return 42;
  }, createHash('sha256').update(archive).digest('hex'));
  assert.equal(result, 42);
  assert.ok(archive.every(b => !b));
  assert.ok(held.every(b => !b));
});

test('trusted digest covers header changes as well as body', async () => {
  const archive = await captureEvents(source());
  const digest = createHash('sha256').update(archive).digest('hex');
  const altered = Buffer.from(archive);
  const index = altered.indexOf(Buffer.from('application/json'));
  assert.ok(index > 0);
  altered[index] = 'A'.charCodeAt(0);
  assert.equal(decodeEvents(altered).length, 2);
  await assert.rejects(withArchive([altered], altered.length, () => assert.fail('restore called'), digest), /digest/);
  assert.ok(altered.every(b => !b));
  assert.equal(await withArchive([archive], archive.length, () => true, digest), true);
  assert.ok(archive.every(b => !b));
});

test('handoff refuses an absent digest even for a well-formed archive', async () => {
  const archive = await captureEvents(source());
  await assert.rejects(withArchive([archive], archive.length, () => true), /digest/);
  assert.ok(archive.every(b => !b));
});

test('a failed capture leaves no body in its single allocation', async () => {
  const alloc = Buffer.alloc, held = [];
  Buffer.alloc = (...args) => { const b = alloc(...args); held.push(b); return b; };
  const client = source();
  let lists = 0;
  const list = client.list;
  client.list = input => { if (++lists > 2) throw Error('second listing'); return list(input); };
  try { await assert.rejects(captureEvents(client), /^Error: event capture failed$/); }
  finally { Buffer.alloc = alloc; }
  const large = held.filter(b => b.length > 1024 ** 2);
  assert.equal(large.length, 1);
  assert.ok(large[0].every(b => !b));
});
