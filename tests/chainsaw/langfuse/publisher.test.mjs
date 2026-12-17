import assert from 'node:assert/strict';
import test from 'node:test';
import { fixture } from './pod-fixture.mjs';
import { packPublic, publishChecked } from '../../../scripts/incident/langfuse-peers.mjs';

test('publisher authenticates every proposed line before writing anything', async t => {
  const all = ['capture','manager','transfer','store','restore'].map((r,i) => fixture(r,String(i+1)));
  const other = [fixture('capture','1'),fixture('manager','2')];
  t.after(() => [...all,...other].forEach(x => x.local.dispose()));
  const inputs = all.map(x => x.args);
  const lines = packPublic(inputs);
  const ns = 'codex-drive-backup';
  const pods = inputs.slice(1).map(({ before, role }) => ({
    ...before, kind: 'Pod', apiVersion: 'v1',
    metadata: { ...before.metadata, name: 'boxp-1285-' + role },
  }));
  let writes = 0;
  const pin = { uid: 'aaaabbbb-1234-1234-1234-123456789abc', resourceVersion: '1' };
  const options = {
    pin, uid: inputs[0].before.metadata.uid, localLine: inputs[0].observed[0],
    lines, deadline: performance.now()+5000,
    get: async ({ path }) => ({ status: 200, body: structuredClone(pods.find(p =>
      path === '/api/v1/namespaces/' + ns + '/pods/' + p.metadata.name)) }),
    patch: async request => {
      writes++;
      assert.equal(request.body[3].value, lines);
      return { status: 200, body: { apiVersion: 'v1', kind: 'ConfigMap', immutable: true,
        metadata: { ...pin, resourceVersion: '2', name: 'boxp-1285-public-peers', namespace: ns },
        data: { ticket: 'BOXP-1285', public: lines } } };
    },
  };
  for (const override of [
    { lines: lines + '\n' }, { uid: inputs[1].before.metadata.uid }, { deadline: performance.now()-1 },
    ...other.map((x,i) => ({ lines: lines.replace(inputs[i].observed[0],x.args.observed[0]) })),
    { get: async () => ({ status: 403 }) },
    ...[
      p => p.metadata.name += '-other', p => p.metadata.namespace = 'other',
      p => p.metadata.uid = pin.uid, p => p.metadata.deletionTimestamp = 'now',
      p => p.status.containerStatuses[0].state = {}, p => p.status.containerStatuses[1].restartCount++,
      p => p.status.containerStatuses[1].state.terminated.message += 'extra',
      p => p.status.containerStatuses[1].state.terminated.exitCode = 1,
    ].map(change => ({ get: async q => {
      const res = await options.get(q);
      if (q.path.endsWith('restore')) change(res.body);
      return res;
    } })),
  ]) await assert.rejects(publishChecked({ ...options, ...override }));
  assert.equal(writes, 0);
  await publishChecked(options);
  assert.equal(writes, 1);
});

test('a late successful publication is unknown, never a success or a retry', async t => {
  const all = ['capture','manager','transfer','store','restore'].map((r,i) => fixture(r,String(i+1)));
  t.after(() => all.forEach(x => x.local.dispose()));
  const lines = packPublic(all.map(x => x.args));
  const pin = { uid: 'aaaabbbb-1234-1234-1234-123456789abc', resourceVersion: '1' };
  const deadline = performance.now()+300;
  const calls = [];
  const options = { pin, uid: all[0].args.before.metadata.uid, localLine: all[0].args.observed[0],
    deadline, lines, get: async ({ path }) => {
      const { before, role } = all.find(x => path.endsWith('-'+x.args.role)).args;
      return { status: 200, body: { ...before, kind: 'Pod', apiVersion: 'v1',
        metadata: { ...before.metadata, name: 'boxp-1285-'+role } } };
    }, patch: async request => {
      calls.push(request.remaining);
      await new Promise(resolve => setTimeout(resolve, 310));
      return { status: 200, body: { apiVersion: 'v1', kind: 'ConfigMap', immutable: true,
        metadata: { ...pin, resourceVersion: '2', name: 'boxp-1285-public-peers', namespace: 'codex-drive-backup' },
        data: { ticket: 'BOXP-1285', public: lines } } };
    } };
  await assert.rejects(publishChecked(options));
  assert.equal(calls.length, 1);
  assert.ok(calls[0] > 0 && calls[0] <= 300);
});
