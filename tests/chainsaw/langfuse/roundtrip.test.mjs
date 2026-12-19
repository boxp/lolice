import { mockRoundtrip } from './mock-roundtrip.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { mkdtempSync, writeFileSync, existsSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { captureEvents, restoreEvents, compareEvents } from '../../../scripts/incident/langfuse-events.mjs';
import { manageTransfer } from '../../../scripts/incident/langfuse-manager.mjs';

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
for (const corrupt of [false, true]) test(corrupt ? 'damaged readback stops before restore' :
  '127 synthetic events over mutually authenticated connections', { skip: !binary || !root }, async () => {
  const input = await captureEvents(fixture(corrupt ? 1 : 127)), target = fixture(0);
  try {
    // The fixed MinIO test can bind the same ports in another test worker.
    const ips = { capture: '127.0.2.2', manager: '127.0.2.3', transfer: '127.0.2.4',
      restore: '127.0.2.5', store: '127.0.2.6' };
    await mockRoundtrip(input, { binary, root, corrupt, ips, onRestore: async data => {
      await restoreEvents(data, target);
      await compareEvents(data, target);
    } });
    if (!corrupt) {
      await compareEvents(input, target);
      assert.equal(target.rows.size, 127);
    }
  } finally { input.fill(0); }
});

test('lost write acknowledgement discards local repository without read or retry',
  { skip: !binary || !root }, async () => {
    const parent = mkdtempSync(join(root, 'lost-'));
    try {
      const passwordFile = join(parent, 'synthetic');
      writeFileSync(passwordFile, randomBytes(32).toString('hex'), { mode: 0o600 });
      const input = await captureEvents(fixture(1));
      let calls = 0;
      await assert.rejects(manageTransfer(input, {
        binary, passwordFile, parent,
        transfer: async () => { calls++; return Buffer.alloc(0); },
        restore: async () => assert.fail('unexpected restore'),
      }), /^Error: missing acknowledgement$/);
      assert.equal(calls, 1);
      assert.ok(input.every(byte => byte === 0));
      assert.equal(existsSync(join(parent, 'manager-work')), false);
    } finally { rmSync(parent, { recursive: true, force: true }); }
  });

test('manager rejects a second delivery even after the first failed', async () => {
  const { receiveOnce } = await import('../../../scripts/incident/langfuse-manager.mjs');
  let calls = 0;
  const receive = receiveOnce(async () => { calls++; throw Error('synthetic failure'); });
  const first = Buffer.of(3), second = Buffer.of(4);
  await assert.rejects(receive(first), /synthetic failure/);
  await assert.rejects(receive(second), /duplicate/);
  assert.equal(calls, 1);
  assert.equal(first[0] + second[0], 0);
});

test('overlapping manager delivery cannot start a second write or acknowledge early', async () => {
  const { receiveOnce } = await import('../../../scripts/incident/langfuse-manager.mjs');
  const hold = Promise.withResolvers();
  let calls = 0, acknowledged = false;
  const receive = receiveOnce(async () => { calls++; await hold.promise; });
  const first = receive(Buffer.of(3)).then(reply => { acknowledged = true; return reply; });
  await assert.rejects(receive(Buffer.of(4)), /duplicate/);
  assert.equal(calls, 1);
  assert.equal(acknowledged, false);
  hold.resolve();
  assert.deepEqual(await first, Buffer.of(1));
});
