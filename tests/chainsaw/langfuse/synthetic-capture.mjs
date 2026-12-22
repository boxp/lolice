import assert from 'node:assert/strict';
import { fork } from 'node:child_process';
import { randomBytes, createHash } from 'node:crypto';
import { once } from 'node:events';
import { mockRoundtrip } from './mock-roundtrip.mjs';
import { captureEvents, decodeEvents } from '../../../scripts/incident/langfuse-events.mjs';
import { servePermit } from '../../../scripts/incident/langfuse-local.mjs';
import { fixture } from './pod-fixture.mjs';
import { bindPod } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';

const Bucket = 'langfuse';

export function syntheticCapture(root, binary, pod = false, { puts = pod ? 1 : 4, slow = false } = {}) {
  return async ({ src, count, dir, credentials }) => {
    const hashes = new Map();
    let sample;
    for (let i = 1; i <= count; i++) {
      const Body = randomBytes((pod ? 16 : 256) * 1024);
      if (i === 1) sample = Buffer.from(Body.subarray(0, 64));
      hashes.set('events/' + i, createHash('sha256').update(Body).digest('hex'));
      await src.put({ Bucket, Key: 'events/' + i, Body,
        Metadata: { id: String(i) }, ContentType: 'application/json' });
    }
    await src.put({ Bucket, Key: 'other', Body: 'excluded' });
    const data = await admittedCapture({ hashes, sample, count, dir, credentials, root, binary, pod, puts, slow });
    await src.put({ Bucket, Key: 'events/compressed', Body: 'fixture', ContentEncoding: 'gzip' });
    await assert.rejects(captureEvents(src), /^Error: event capture failed$/);
    return data;
  };
}

async function admittedCapture({ hashes, sample, count, dir, credentials, root, binary, pod, puts, slow }) {
  const pin = { uid: 'fixture', resourceVersion: '10' };
  const manager = fixture('manager', '2');
  const self = bindPod(manager.args);
  let patches = 0, deliveries = 0, permit, data, child, duty;
  try {
    const path = '\0' + randomBytes(20).toString('hex');
    permit = await servePermit({ path, pin, deadline: performance.now() + 240000, patch: async () => {
      patches++;
      return { status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1',
        metadata: { name: 'langfuse-events-boxp-1285', namespace: 'langfuse', uid: pin.uid, resourceVersion: '11' },
        immutable: true, data: { state: 'ready', spent: 'true' } } };
    } });
    child = fork(new URL(pod ? './pod-audit.mjs' : './audit-minio.mjs', import.meta.url), [], {
      cwd: dir, env: { RESTIC_TEST_TMPDIR: root }, timeout: 300000,
    });
    const exited = once(child, 'exit');
    const [capture] = await Promise.race([once(child, 'message'), exited.then(() => [])]);
    assert.ok(capture, 'capture must publish its identity');
    await mockRoundtrip(null, { binary, root: dir, puts, external: {
      capture, manager, sample,
      async send(port) {
        // Run 20 ms of every 100 ms to approximate the audit Pod's 200m CPU limit.
        if (slow) duty = setInterval(() => {
          child.kill('SIGSTOP');
          setTimeout(() => child.kill('SIGCONT'), 80);
        }, 100);
        child.send({ path, credentials, peer: self, port, count, pin });
        assert.deepEqual(await exited, [0, null]);
      },
    }, onRestore: async payload => {
      deliveries++;
      data = Buffer.from(payload);
    } });
    assert.deepEqual([patches, deliveries], [1, 1]);
    const rows = decodeEvents(data);
    assert.equal(rows.length, count);
    for (const { Key, Body, Metadata, ContentType } of rows) {
      assert.equal(createHash('sha256').update(Body).digest('hex'), hashes.get(Key));
      assert.equal(ContentType, 'application/json');
      assert.deepEqual(Metadata, { id: Key.slice('events/'.length) });
      hashes.delete(Key);
    }
    assert.equal(hashes.size, 0);
    return data;
  } catch (error) {
    data?.fill(0);
    throw error;
  } finally {
    clearInterval(duty);
    if (child && child.exitCode === null) child.kill('SIGCONT');
    if (child && child.exitCode === null && !child.signalCode) child.kill();
    await permit?.close();
    manager.local.dispose();
  }
}
