import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { mkdtempSync, writeFileSync, existsSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { manageTransfer } from '../../../scripts/incident/langfuse-manager.mjs';
import { listenChannel, exchange, exchangeWhenReady, roleLink } from '../../../scripts/incident/langfuse-channel.mjs';
import { dedicatedStore } from '../../../scripts/incident/langfuse-store.mjs';
import { mockDrive } from './drive-http.mjs';
import { listenReceiver } from '../../../scripts/incident/langfuse-receiver.mjs';
import { fixture, rehearsalIPs } from './pod-fixture.mjs';
import { bindPod, podChannel } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { identities } from './channel-fixture.mjs';
import { decodeEvents } from '../../../scripts/incident/langfuse-events.mjs';

// Synthetic credentials and local HTTPS only. Hand off only the verified readback.
export async function mockRoundtrip(input, { binary, root, corrupt = false, onRestore, ips = rehearsalIPs }) {
  const dir = mkdtempSync(join(root, 'events-test-'));
  const listeners = [];
  const roles = {};
  try {
    for (const [i, role] of Object.keys(ips).entries()) {
      roles[role] = fixture(role, String(i+1));
      roles[role].record = bindPod(roles[role].args);
    }
    const options = (local, peer, maxRequest, maxResponse, link) => {
      const { local: identity, record } = roles[local];
      return { ...podChannel(identity, record.uid, record, roles[peer].record),
        link, maxRequest, maxResponse, timeoutMs: 120000 };
    };
    const connect = async (from, to, request, response, handler) => {
      const link = roleLink(from, to, ips);
      const signalReady = from === 'capture';
      const listener = await listenChannel({ ...options(to, from, request, response, link), signalReady }, handler);
      listeners.push(listener);
      const client = options(from, to, request, response, link);
      return data => signalReady ? exchangeWhenReady(client, link.port, () => Buffer.from(data))
        : exchange(client, link.port, data);
    };
    const passwordFile = join(dir, 'synthetic');
    const secret = randomBytes(32).toString('hex');
    writeFileSync(passwordFile, secret, { mode: 0o600 });
    const sample = decodeEvents(input)[0].Body.subarray(0, 64);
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
    const storeLink = roleLink('transfer', 'store', ips);
    const receiver = await listenReceiver(options('store', 'transfer', limit, limit, storeLink), { pin, patch }, store);
    listeners.push(receiver);
    const forward = bytes => exchange(options('transfer', 'store', limit, limit, storeLink), receiver.port, bytes);
    const transfer = await connect('manager', 'transfer', limit, limit, async bytes => {
      if (bytes.length) {
        writes++;
        assert.equal(bytes.subarray(0, 8).toString(), 'LFSEAL01');
        assert.equal(bytes.includes('BOXP1285'), false);
        assert.equal(bytes.includes(secret), false);
        assert.equal(bytes.includes(sample), false);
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
      await onRestore(data);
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
    if (corrupt) {
      await assert.rejects(submit(input));
      assert.equal(rejected, true);
      assert.equal(restores, 0);
    } else {
      assert.deepEqual(await submit(input), ack);
      assert.equal(restores, 1);
    }
    assert.deepEqual(drive.calls.filter(c => c.startsWith('POST ')), ['POST /token', 'POST /upload/drive/v3/files']);
    assert.equal(drive.calls.filter(c => c.startsWith('PUT ')).length, corrupt ? 1 : 4);
    assert.equal(writes, 1);
    assert.equal(reads, 1);
    assert.equal(existsSync(join(dir, 'manager-work')), false);
  } finally {
    try { await Promise.all(listeners.map(server => server.close())); }
    finally {
      for (const role of Object.values(roles)) role.local.dispose();
      rmSync(dir, { recursive: true, force: true });
    }
    assert.equal(existsSync(dir), false);
  }
}
