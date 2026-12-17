// Synthetic users in api-race.sh's private API only.
import assert from 'node:assert/strict';
import { mkdirSync, readFileSync, symlinkSync, writeFileSync } from 'node:fs';
import { fixture } from './pod-fixture.mjs';
import { createPublisher, createPublicReader } from '../../../scripts/incident/langfuse-api.mjs';
import { exchange, listenChannel } from '../../../scripts/incident/langfuse-channel.mjs';
import { mountedPeers, publication, readCapture } from '../../../scripts/incident/langfuse-peers.mjs';

const pin = JSON.parse(readFileSync('peers-pin'));
const opts = { serviceIP: '127.0.0.1', port: 6443, testOnly: true, ca: readFileSync('crt') };
const reader = createPublicReader({ ...opts, token: 'test-reader' });
const all = ['capture','manager','transfer','store','restore'].map((r,i) => fixture(r,String(i+1)));
const inputs = all.map(x => x.args);
const start = performance.now(), deadline = start + 5000;
const read = () => readCapture(pin, reader, deadline, inputs[0].before.metadata.uid, all[0].local);
const send = () => publication(pin, inputs, createPublisher({ ...opts, token: 'test-publisher' }));
try {
  if (process.argv[2] === 'publish') {
    const pending = read();
    pending.catch(() => {});
    const results = await Promise.allSettled([send(), send()]);
    assert.equal(results.filter(x => x.status === 'fulfilled').length, 1);
    const capture = await pending;
    assert.deepEqual(capture('manager').ca, all[1].local.cert);
    console.log('one publication and authenticated read in ms', Math.ceil(performance.now()-start));
    // Model the volume layout from an actual API read. No kubelet in envtest.
    const { body } = await reader({ method: 'GET', remaining: deadline-performance.now(),
      path: '/api/v1/namespaces/codex-drive-backup/configmaps/boxp-1285-public-peers' });
    assert.equal(body.immutable, true);
    assert.equal(body.metadata.uid, pin.uid);
    mkdirSync('..version');
    for (const field of ['ticket', 'public']) writeFileSync('..version/' + field, body.data[field]);
    symlinkSync('..version', '..data');
    const peers = [capture, ...await Promise.all(inputs.slice(1).map((args,i) =>
      mountedPeers('.', deadline, args.role, args.before.metadata.uid, all[i+1].local)))];
    for (const [a,b] of [[0,1],[1,2],[1,4],[2,3]]) {
      const limits = { maxRequest: 1, maxResponse: 1, timeoutMs: 1000 };
      const server = await listenChannel({ ...limits, ...peers[b](inputs[a].role) }, data => data);
      try {
        const client = { ...limits, ...peers[a](inputs[b].role) };
        assert.deepEqual(await exchange(client, server.port, Buffer.of(1)), Buffer.of(1));
      } finally { await server.close(); }
    }
    assert.ok(performance.now() < deadline);
    console.log('four mutual TLS exchanges with simulated projection in ms', Math.ceil(performance.now()-start));
    await assert.rejects(send());
  } else {
    await assert.rejects(read());
    await assert.rejects(send());
  }
} finally { all.forEach(x => x.local.dispose()); }
