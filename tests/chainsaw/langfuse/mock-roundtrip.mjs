import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { mkdirSync, symlinkSync, mkdtempSync, writeFileSync, existsSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { maxArchive } from '../../../argoproj/langfuse/files/langfuse-limits.mjs';
import { listenManager } from '../../../scripts/incident/langfuse-manager-server.mjs';
import { listenTransfer, listenRestore } from '../../../scripts/incident/langfuse-roles.mjs';
import { exchangeWhenReady, roleLink } from '../../../scripts/incident/langfuse-channel.mjs';
import { dedicatedStore } from '../../../scripts/incident/langfuse-store.mjs';
import { mockDrive } from './drive-http.mjs';
import { listenReceiver } from '../../../scripts/incident/langfuse-receiver.mjs';
import { fixture, rehearsalIPs } from './pod-fixture.mjs';
import { mountedPeers, packPublic } from '../../../scripts/incident/langfuse-peers.mjs';
import { bindAddresses } from '../../../scripts/incident/langfuse-addresses.mjs';
import { podChannel } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { identity } from '../../../argoproj/langfuse/files/langfuse-identity.mjs';
import { X509Certificate } from 'node:crypto';
import { decodeEvents } from '../../../scripts/incident/langfuse-events.mjs';

// Synthetic credentials and local HTTPS only. Hand off only the verified readback.
export async function mockRoundtrip(input, { binary, root, puts = 4, corrupt = false, omitStore = false, onRestore, external, ips = rehearsalIPs }) {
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
    const order = ['capture','manager','transfer','store','restore'];
    const lines = packPublic(order.map(role => roles[role].args)).split('\n');
    if (omitStore) lines.splice(3, 1);
    const mount = join(dir, 'projection');
    const revision = join(mount, '..v1');
    mkdirSync(revision, { recursive: true });
    writeFileSync(join(revision, 'ticket'), 'BOXP-1285');
    writeFileSync(join(revision, 'public'), lines.join('\n'));
    symlinkSync('..v1', join(mount, '..data'));
    const peers = {};
    for (const role of order.slice(1)) {
      peers[role] = await mountedPeers(mount, performance.now() + 120000,
        role, records[role].uid, roles[role].local);
    }
    const roleOptions = role => ({ ips: bound.ips, timeoutMs: 180000, peer: peers[role] });
    const passwordFile = join(dir, 'synthetic');
    const secret = randomBytes(32).toString('hex');
    writeFileSync(passwordFile, secret, { mode: 0o600 });
    const sample = external?.sample ?? decodeEvents(input)[0].Body.subarray(0, 64);
    // A separate ephemeral localhost certificate for the fake HTTPS server.
    const server = identity('manager'), peer = identity('capture');
    listeners.push({ close() { server.dispose(); peer.dispose(); } });
    const { cert, key } = server.channel('capture', peer.cert, new X509Certificate(peer.cert).fingerprint256);
    const tls = { cert, key, ca: cert };
    const drive = await mockDrive(undefined, tls);
    const store = dedicatedStore(() => ({
      client_id: 'fixture', client_secret: 'synthetic', token: '{"refresh_token":"fixture"}',
    }), { ca: tls.ca, port: drive.port });
    listeners.push(drive);
    const ack = Buffer.of(1);
    let writes = 0, reads = 0, restores = 0;
    const pin = { uid: 'store-uid', resourceVersion: '1' };
    let ready = true;
    const patch = async () => {
      if (!ready) throw Error();
      ready = false;
      return { status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1',
        metadata: { namespace: 'codex-drive-backup', name: 'langfuse-store-boxp-1285', uid: pin.uid, resourceVersion: '2' },
        immutable: true, data: { state: 'ready', spent: 'true' } } };
    };
    const storeLink = roleLink('transfer', 'store', bound.ips);
    const checkedStore = async bytes => {
      writes++;
      assert.equal(bytes.subarray(0, 8).toString(), 'LFSEAL01');
      assert.equal(bytes.includes('BOXP1285'), false);
      assert.equal(bytes.includes(secret), false);
      assert.equal(bytes.includes(sample), false);
      const fetch = await store(bytes);
      return async () => {
        reads++;
        assert.equal(existsSync(join(dir, 'manager-work')), false);
        const copy = await fetch();
        if (corrupt) copy[68] ^= 1;
        return copy;
      };
    };
    listeners.push(await listenReceiver({ ...peers.store('transfer'), link: storeLink,
      timeoutMs: 180000 }, { pin, patch }, checkedStore));
    listeners.push(await listenTransfer(roleOptions('transfer')));
    listeners.push(await listenRestore({ ...roleOptions('restore'), restore: async data => {
      restores++;
      await onRestore(data);
    } }));
    const manager = await listenManager({ ...roleOptions('manager'), binary, passwordFile, parent: dir });
    listeners.push(manager);
    const submit = () => {
      if (external) return external.send(manager.port);
      const link = roleLink('capture', 'manager', bound.ips);
      const client = { ...podChannel(roles.capture.local, records.capture.uid, records.capture, records.manager),
        link, maxRequest: maxArchive, maxResponse: 1, timeoutMs: 180000 };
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
    assert.equal(drive.calls.filter(c => c.startsWith('PUT ')).length, corrupt ? 1 : puts);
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
