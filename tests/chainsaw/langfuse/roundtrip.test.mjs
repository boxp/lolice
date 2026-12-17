import test from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes, X509Certificate } from 'node:crypto';
import { mkdtempSync, writeFileSync, existsSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { captureEvents, restoreEvents, compareEvents } from '../../../scripts/incident/langfuse-events.mjs';
import { manageTransfer } from '../../../scripts/incident/langfuse-manager.mjs';
import { listenChannel, exchange } from '../../../scripts/incident/langfuse-channel.mjs';
import { dedicatedStore } from '../../../scripts/incident/langfuse-store.mjs';
import { mockDrive } from './drive-http.mjs';
import { listenReceiver } from '../../../scripts/incident/langfuse-receiver.mjs';
import { identities } from './channel-fixture.mjs';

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
  const dir = mkdtempSync(join(root, 'events-test-'));
  const listeners = [];
  try {
    const roles = identities(dir, ['capture', 'manager', 'transfer', 'restore', 'broker']);
    const options = (local, peer, maxRequest, maxResponse) => ({
      ...roles[local], peerFingerprint: new X509Certificate(roles[peer].cert).fingerprint256,
      maxRequest, maxResponse, timeoutMs: 120000,
    });
    const connect = async (from, to, request, response, handler) => {
      const listener = await listenChannel(options(to, from, request, response), handler);
      listeners.push(listener);
      return data => exchange(options(from, to, request, response), listener.port, data);
    };
    const passwordFile = join(dir, 'synthetic');
    const secret = randomBytes(32).toString('hex');
    writeFileSync(passwordFile, secret, { mode: 0o600 });
    const source = fixture(corrupt ? 1 : 127), target = fixture(0);
    const tls = identities(dir, ['google']).google;
    const drive = await mockDrive(undefined, tls);
    const store = dedicatedStore(() => ({
      client_id: 'fixture', client_secret: 'synthetic', token: '{"refresh_token":"fixture"}',
    }), { ca: tls.ca, port: drive.port });
    listeners.push(drive);
    const ack = Buffer.of(1);
    let writes = 0, reads = 0, restores = 0;
    const limit = 64 * 1024 * 1024;
    const pin = { uid: 'store-uid', resourceVersion: '1' };
    let ready = true;
    const patch = async () => {
      if (!ready) throw Error();
      ready = false;
      return { status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1',
        metadata: { namespace: 'codex-drive-backup', name: 'langfuse-store-boxp-1285', uid: pin.uid, resourceVersion: '2' },
        immutable: true, data: { state: 'spent' } } };
    };
    const receiver = await listenReceiver(options('broker', 'transfer', limit, limit), { pin, patch }, store);
    listeners.push(receiver);
    const forward = bytes => exchange(options('transfer', 'broker', limit, limit), receiver.port, bytes);
    const transfer = await connect('manager', 'transfer', limit, limit, async bytes => {
      if (bytes.length) {
        writes++;
        assert.equal(bytes.subarray(0, 8).toString(), 'LFSEAL01');
        assert.equal(bytes.includes('BOXP1285'), false);
        assert.equal(bytes.includes(secret), false);
        assert.equal(bytes.includes(source.rows.get('events/0').Body.subarray(0, 64)), false);
        return forward(bytes);
      }
      reads++;
      assert.equal(existsSync(join(dir, 'manager-work')), false);
      const copy = await forward(bytes);
      if (corrupt) copy[0] ^= 1;
      return copy;
    });
    const restore = await connect('manager', 'restore', limit, 1, async data => {
      restores++;
      await restoreEvents(data, target);
      await compareEvents(data, target);
      return ack;
    });
    let rejected = false;
    const submit = await connect('capture', 'manager', limit, 1, async data => {
      try {
        await manageTransfer(data, { binary, passwordFile, parent: dir, transfer, restore });
        return ack;
      } catch (error) {
        rejected = error.message === 'Seal operation failed';
        throw error;
      }
    });
    const input = await captureEvents(source);
    if (corrupt) {
      await assert.rejects(submit(input));
      assert.equal(rejected, true);
      assert.equal(restores, 0);
    } else {
      assert.deepEqual(await submit(input), ack);
      assert.equal(restores, 1);
      await compareEvents(input, target);
      assert.equal(target.rows.size, 127);
    }
    assert.deepEqual(drive.calls.filter(c => c.startsWith('POST ')), ['POST /token', 'POST /upload/drive/v3/files']);
    assert.equal(drive.calls.filter(c => c.startsWith('PUT ')).length, corrupt ? 1 : 4);
    assert.equal(writes, 1);
    assert.equal(reads, 1);
    assert.equal(existsSync(join(dir, 'manager-work')), false);
    input.fill(0);
  } finally {
    try { await Promise.all(listeners.map(server => server.close())); }
    finally { rmSync(dir, { recursive: true, force: true }); }
    assert.equal(existsSync(dir), false);
  }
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
