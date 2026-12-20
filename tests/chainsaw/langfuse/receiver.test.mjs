import test from 'node:test';
import assert from 'node:assert/strict';
import { X509Certificate } from 'node:crypto';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { identities } from './channel-fixture.mjs';
import { exchange } from '../../../scripts/incident/langfuse-channel.mjs';
import { listenReceiver } from '../../../scripts/incident/langfuse-receiver.mjs';

const body = Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(61)]);
const read = Buffer.alloc(0);

for (const fail of [false, true]) test('single admission across listeners and restart, failure=' + fail, async t => {
  const dir = mkdtempSync(join(tmpdir(), 'receiver-'));
  const servers = [];
  t.after(async () => {
    await Promise.all(servers.map(s => s.close()));
    rmSync(dir, { recursive: true });
  });
  const roles = identities(dir, ['broker', 'transfer', 'manager']);
  const opts = (local, peer) => ({
    ...roles[local], peerFingerprint: new X509Certificate(roles[peer].cert).fingerprint256,
    maxRequest: 1024, maxResponse: 1024, timeoutMs: 5000,
  });
  let writes = 0, ready = true, patches = 0;
  const pin = { uid: 'store-uid', resourceVersion: '1' };
  const patch = async request => {
    patches++;
    assert.equal(request.path, '/api/v1/namespaces/codex-drive-backup/configmaps/langfuse-store-boxp-1285');
    if (!ready) throw Error();
    ready = false;
    return { status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1',
      metadata: { namespace: 'codex-drive-backup', name: 'langfuse-store-boxp-1285', uid: pin.uid, resourceVersion: '2' },
      immutable: true, data: { state: 'ready', spent: 'true' } } };
  };
  const start = async () => {
    const server = await listenReceiver(opts('broker', 'transfer'), { pin, patch }, async data => {
      writes++;
      assert.deepEqual(data, body);
      if (fail) throw Error('response lost');
      return async () => data;
    });
    servers.push(server);
    return (data, who = 'transfer') => exchange(opts(who, 'broker'), server.port, data);
  };
  const a = await start(), b = await start();
  await assert.rejects(a(body, 'manager'));
  await assert.rejects(a(read));
  await assert.rejects(a(Buffer.alloc(69)));
  assert.equal(writes, 0);
  const results = await Promise.allSettled([a(body), b(body)]);
  const win = results.findIndex(r => r.status === 'fulfilled');
  assert.equal(results.filter(r => r.status === 'fulfilled').length, fail ? 0 : 1);
  if (!fail) {
    assert.deepEqual(results[win].value, Buffer.of(1));
    await assert.rejects([b, a][win](read));
    const reads = await Promise.allSettled([[a, b][win](read), [a, b][win](read)]);
    assert.deepEqual(reads.filter(r => r.status === 'fulfilled').map(r => r.value), [body]);
  }
  await Promise.all(servers.splice(0).map(s => s.close()));
  const restarted = await start();
  await assert.rejects(restarted(body));
  await assert.rejects(restarted(read));
  assert.equal(writes, 1);
  assert.equal(patches, 3);
});
