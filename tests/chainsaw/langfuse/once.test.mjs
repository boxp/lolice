import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { captureOnce, consumeOnce } from '../../../scripts/incident/langfuse-once.mjs';

const pin = Object.freeze({ uid: '21069604-bd8b-4e22-95f6-7be7e96860d8', resourceVersion: '111' });
const name = 'langfuse-events-boxp-1285';
const request = {
  method: 'PATCH', path: '/api/v1/namespaces/langfuse/configmaps/' + name,
  contentType: 'application/json-patch+json',
  body: [
    { op: 'test', path: '/metadata/uid', value: pin.uid },
    { op: 'test', path: '/metadata/resourceVersion', value: '111' },
    { op: 'test', path: '/data', value: { state: 'ready' } },
    { op: 'add', path: '/data/spent', value: 'true' },
    { op: 'add', path: '/immutable', value: true },
  ],
};
const ack = () => ({ status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1',
  metadata: { name, namespace: 'langfuse', uid: pin.uid, resourceVersion: '112' },
  immutable: true, data: { state: 'ready', spent: 'true' } } });

function fixture(store = false) {
  const calls = [];
  let ready = true, starts = 0;
  async function attempt(op, delay = async () => {}) {
    if (op === 'replaced') ready = false;
    const patch = async input => {
      calls.push(input);
      if (!ready || op === 'rejected') return { status: 409 };
      ready = false;
      await delay();
      if (op === 'lost') throw Error('sensitive');
      const result = ack();
      if (store) Object.assign(result.body.metadata, {
        name: 'langfuse-store-boxp-1285', namespace: 'codex-drive-backup',
      });
      return result;
    };
    if (store) {
      await consumeOnce(pin, patch, 'store');
      starts++;
      if (op === 'failed') throw Error('failed after admission');
      return;
    }
    const item = { Key: 'events/test', Size: 1, ETag: '"1"', LastModified: new Date(1000) };
    let first = true;
    return captureOnce(pin, patch, {
      async list() {
        if (first) starts++;
        first = false;
        if (op === 'failed') throw Error('sensitive');
        return { Contents: [item], IsTruncated: false };
      },
      async get() {
        return { ...item, ContentLength: 1, ContentType: 'application/json', Metadata: {}, Body: [Buffer.of(1)] };
      },
    });
  }
  return { attempt, calls, starts: () => starts };
}

test('only the original acknowledgement permits capture, even across overlap', async () => {
  const f = fixture();
  const hold = Promise.withResolvers();
  const winner = f.attempt('ok', () => hold.promise);
  await assert.rejects(f.attempt('ok'));
  await assert.rejects(f.attempt('replaced'));
  assert.equal(f.starts(), 0);
  hold.resolve();
  assert.ok(Buffer.isBuffer(await winner));
  assert.equal(f.starts(), 1);
  assert.deepEqual(f.calls, [request, request, request]);
});

test('lost acknowledgement and interrupted capture both consume the right', async () => {
  for (const op of ['lost', 'failed']) {
    const f = fixture();
    await assert.rejects(f.attempt(op), { message: 'one-time capture failed' });
    await assert.rejects(f.attempt('ok'));
    assert.equal(f.starts(), Number(op === 'failed'));
    assert.deepEqual(f.calls, [request, request]);
  }
});

test('reject missing pins before transport and invalid responses before listing', async () => {
  let calls = 0;
  for (const invalid of [null, {}, { ...pin, uid: '' }, { ...pin, resourceVersion: 111 }]) {
    await assert.rejects(captureOnce(invalid, () => { calls++; }, {}));
  }
  assert.equal(calls, 0);
  for (const mutate of [
    r => r.status = 201, r => r.body.kind = 'Secret', r => r.body.apiVersion = 'other',
    r => r.body.metadata.name = 'other', r => r.body.metadata.namespace = 'other',
    r => r.body.metadata.uid = 'other', r => r.body.metadata.resourceVersion = '111',
    r => delete r.body.metadata.resourceVersion, r => r.body.immutable = false,
    r => delete r.body.data.spent, r => r.body.data.state = 'other', r => r.body.data.extra = 'unexpected',
    r => r.body.metadata.deletionTimestamp = 'pending',
  ]) {
    const response = ack();
    mutate(response);
    await assert.rejects(captureOnce(pin, async () => response, { list() { calls++; } }));
  }
  assert.equal(calls, 0);
});

test('serial replay of Lean traces through depth four', { skip: !process.env.ONCE_TRACES }, async () => {
  const lines = readFileSync(process.env.ONCE_TRACES, 'utf8').trimEnd().split('\n');
  assert.equal(new Set(lines).size, 781);
  for (const line of lines) {
    const [expected, names] = line.split(' ');
    const f = fixture();
    for (const op of names ? names.split(',') : []) {
      await f.attempt(op).catch(error => assert.equal(error.message, 'one-time capture failed'));
    }
    const storage = fixture(true);
    for (const op of names ? names.split(',') : []) await storage.attempt(op).catch(() => {});
    assert.equal(storage.starts(), Number(expected), line);
    assert.equal(storage.calls.length, f.calls.length);
    assert.equal(f.starts(), Number(expected), line);
    assert.deepEqual(f.calls, Array(names ? names.split(',').length : 0).fill(request));
  }
});

test('store permit checks the fixed target and rejects invalid acknowledgements', async () => {
  const storeAck = () => ({ status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1',
    metadata: { namespace: 'codex-drive-backup', name: 'langfuse-store-boxp-1285', uid: pin.uid, resourceVersion: '112' },
    immutable: true, data: { state: 'ready', spent: 'true' } } });
  let calls = 0;
  await consumeOnce(pin, async input => {
    calls++;
    assert.deepEqual(input, { ...request, path: '/api/v1/namespaces/codex-drive-backup/configmaps/langfuse-store-boxp-1285' });
    return storeAck();
  }, 'store');
  for (const mutate of [
    r => r.status = 409, r => r.body.metadata.namespace = 'langfuse',
    r => r.body.metadata.name = name, r => r.body.metadata.uid = 'recreated',
    r => r.body.metadata.resourceVersion = pin.resourceVersion,
    r => r.body.data.extra = 'unexpected', r => r.body.immutable = false,
  ]) {
    const response = storeAck();
    mutate(response);
    await assert.rejects(consumeOnce(pin, async () => response, 'store'));
  }
  await assert.rejects(consumeOnce(pin, async () => { throw Error('lost'); }, 'store'));
  await assert.rejects(consumeOnce(pin, () => { calls++; }, 'other'));
  assert.equal(calls, 1);
});
