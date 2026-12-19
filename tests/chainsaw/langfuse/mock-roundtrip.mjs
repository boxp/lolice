import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { mkdtempSync, writeFileSync, existsSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { listenManager } from '../../../scripts/incident/langfuse-manager-server.mjs';
import { listenChannel, exchange, exchangeWhenReady, roleLink } from '../../../scripts/incident/langfuse-channel.mjs';
import { dedicatedStore } from '../../../scripts/incident/langfuse-store.mjs';
import { mockDrive } from './drive-http.mjs';
import { listenReceiver } from '../../../scripts/incident/langfuse-receiver.mjs';
import { fixture, rehearsalIPs } from './pod-fixture.mjs';
import { bindAddresses } from '../../../scripts/incident/langfuse-addresses.mjs';
import { podChannel } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { identities } from './channel-fixture.mjs';
import { decodeEvents } from '../../../scripts/incident/langfuse-events.mjs';

// Synthetic credentials and local HTTPS only. Hand off only the verified readback.
export async function mockRoundtrip(input, { binary, root, corrupt = false, onRestore, external, ips = rehearsalIPs }) {
  const dir = mkdtempSync(join(root, 'events-test-'));
  const listeners = [];
  const roles = {};
  try {
    for (const [i, role] of Object.keys(ips).entries()) {
      if (external && role === 'capture') roles.capture = { args: external.capture };
      else if (external && role === 'manager') roles.manager = external.manager;
      else roles[role] = fixture(role, String(i+1));
      const { before, after } = roles[role].args;
      for (const pod of [before, after]) {
        pod.status.podIP = ips[role];
        pod.status.podIPs = [{ ip: ips[role] }];
      }
    }
    const bound = bindAddresses(Object.values(roles).map(r => r.args));
    const { records } = bound;
    const options = (local, peer, maxRequest, maxResponse, link) => {
      const { local: identity } = roles[local];
      const record = records[local];
      return { ...podChannel(identity, record.uid, record, records[peer]),
        link, maxRequest, maxResponse, timeoutMs: 120000 };
    };
    const listen = async (to, request, response, handler) => {
      const link = roleLink('manager', to, bound.ips);
      listeners.push(await listenChannel(options(to, 'manager', request, response, link), handler));
    };
    const passwordFile = join(dir, 'synthetic');
    const secret = randomBytes(32).toString('hex');
    writeFileSync(passwordFile, secret, { mode: 0o600 });
    const sample = external?.sample ?? decodeEvents(input)[0].Body.subarray(0, 64);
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
    const storeLink = roleLink('transfer', 'store', bound.ips);
    const receiver = await listenReceiver(options('store', 'transfer', limit, limit, storeLink), { pin, patch }, store);
    listeners.push(receiver);
    const forward = bytes => exchange(options('transfer', 'store', limit, limit, storeLink), receiver.port, bytes);
    await listen('transfer', limit, limit, async bytes => {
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
    await listen('restore', limit, 1, async data => {
      restores++;
      try { await onRestore(data); }
      finally { data.fill(0); }
      return ack;
    });
    const manager = await listenManager({ ips: bound.ips, binary, passwordFile, parent: dir,
      timeoutMs: 120000, peer: role => podChannel(roles.manager.local, records.manager.uid,
        records.manager, records[role]) });
    listeners.push(manager);
    const submit = () => {
      if (external) return external.send(manager.port);
      const link = roleLink('capture', 'manager', bound.ips);
      const client = options('capture', 'manager', 34 * 1024 ** 2, 1, link);
      return exchangeWhenReady(client, manager.port, () => Buffer.from(input));
    };
    if (corrupt) {
      await assert.rejects(submit());
      await assert.rejects(manager.completed, /^Error: Seal operation failed$/);
      assert.equal(restores, 0);
    } else {
      const result = await submit();
      if (!external) assert.deepEqual(result, ack);
      await manager.completed;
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
      for (const role of Object.values(roles)) if (role !== external?.manager) role.local?.dispose();
      rmSync(dir, { recursive: true, force: true });
    }
    assert.equal(existsSync(dir), false);
  }
}
