import test from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { mkdtempSync, writeFileSync, cpSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { captureEvents, restoreEvents, compareEvents } from '../../../scripts/incident/langfuse-events.mjs';
import { saveRestic, readRestic } from '../../../scripts/incident/langfuse-restic.mjs';

function fixture(count) {
  const rows = new Map();
  for (let i = 0; i < count; i++) {
    const Key = 'events/' + i;
    rows.set(Key, { Key, ContentType: 'application/json', Metadata: { id: String(i) }, Body: randomBytes(256 * 1024) });
  }
  const attrs = row => ({ Key: row.Key, Size: row.Body.length, LastModified: new Date(1000),
    ETag: count ? '"source"' : '"restored"' });
  return {
    rows,
    async list({ Prefix = '' }) {
      return { Contents: [...rows.values()].filter(row => row.Key.startsWith(Prefix)).map(attrs), IsTruncated: false };
    },
    async get({ Key, IfMatch }) {
      const row = rows.get(Key);
      assert.equal(IfMatch, attrs(row).ETag);
      return { ...attrs(row), ...row, ContentLength: row.Body.length, Body: [row.Body] };
    },
    async put({ Bucket, IfNoneMatch, Key, Body, ContentType, Metadata }) {
      assert.equal(Bucket, 'langfuse');
      assert.equal(IfNoneMatch, '*');
      assert.ok(!rows.has(Key));
      rows.set(Key, { Key, Body: Buffer.from(Body), ContentType, Metadata });
    },
  };
}

test('restore checks the entire empty target and validates before any write', async () => {
  const data = await captureEvents(fixture(2));
  const target = fixture(0);
  target.rows.set('other', { Key: 'other', Body: Buffer.alloc(1) });
  await assert.rejects(restoreEvents(data, target));
  assert.equal(target.rows.size, 1);
  target.rows.clear();
  await assert.rejects(restoreEvents(data.subarray(0, -1), target));
  assert.equal(target.rows.size, 0);
  await restoreEvents(data, target);
  assert.equal(target.rows.size, 2);
  await compareEvents(data, target);
  await assert.rejects(restoreEvents(data, target));
  target.rows.get('events/0').Metadata.id = 'changed';
  await assert.rejects(compareEvents(data, target));
  target.rows.get('events/0').Metadata.id = '0';
  target.rows.get('events/1').Body[0] ^= 1;
  await assert.rejects(compareEvents(data, target));
  await assert.rejects(compareEvents(data, fixture(3)));
});

const binary = process.env.RESTIC_TEST_BINARY, root = process.env.RESTIC_TEST_TMPDIR;
test('127 synthetic events through independent restic and empty target', { skip: !binary || !root }, async () => {
  const dir = mkdtempSync(join(root, 'events-test-'));
  try {
    const passwordFile = join(dir, 'synthetic');
    writeFileSync(passwordFile, randomBytes(32).toString('hex'), { mode: 0o600 });
    const repository = join(dir, 'new');
    const source = fixture(127);
    const data = await captureEvents(source);
    const receipt = saveRestic(data, { binary, passwordFile, repository });
    data.fill(0);
    const received = join(dir, 'received');
    cpSync(repository, received, { recursive: true });
    rmSync(repository, { recursive: true });
    const verified = readRestic({ binary, passwordFile, repository: received, ...receipt });
    const target = fixture(0);
    await restoreEvents(verified, target);
    assert.equal(target.rows.size, 127);
    for (const [key, row] of source.rows) {
      const restored = target.rows.get(key);
      assert.ok(row.Body.equals(restored.Body));
      assert.equal(row.ContentType, restored.ContentType);
      assert.deepEqual(row.Metadata, restored.Metadata);
    }
    await compareEvents(verified, target);
    verified.fill(0);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
