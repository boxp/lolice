// Synthetic only. No Kubernetes or object storage client.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { channel } from 'node:diagnostics_channel';
import { setTimeout as sleep } from 'node:timers/promises';

export function checkMounts(role, inspect) {
  assert.equal(inspect('/marker/' + role), 'synthetic-' + role);
  for (const path of ['/marker/' + (role === 'api' ? 'capture' : 'api'),
    '/var/run/secrets/kubernetes.io/serviceaccount/token']) {
    assert.throws(() => inspect(path), { code: 'ENOENT' });
  }
}

export function checkReadOnly(create, remove, replace) {
  for (const op of [create, remove, replace]) assert.throws(op, { code: 'EROFS' });
}

export async function completeProbe(role, check, { write = fs.writeFileSync, log = console.log, sleep: wait = sleep } = {}) {
  const lines = {
    api: 'api marker isolated, connections=2 synthetic-consume=1',
    capture: 'capture marker isolated, EROFS=3 accepted=1 rejected=1',
  };
  assert.ok(Object.hasOwn(lines, role));
  await check();
  write('/dev/termination-log', lines[role] + '\n');
  log(lines[role]);
  await wait(30000);
}

async function probe(role) {
  assert.ok(['api', 'capture'].includes(role));
  assert.equal(process.getuid(), role === 'api' ? 65532 : 65531);
  assert.equal(process.getgid(), 65532);
  checkMounts(role, path => path === '/marker/' + role ? fs.readFileSync(path, 'utf8') : fs.lstatSync(path));
  const { servePermit, localPatch } = await import('./langfuse-local.mjs');
  const { consumeOnce } = await import('./langfuse-once.mjs');
  const path = '/ipc/permit.sock', ready = '/ipc/ready', deadline = 90000;
  const pin = { uid: 'synthetic', resourceVersion: '1' };
  async function waitFor(predicate) {
    while (!predicate()) {
      assert.ok(performance.now() < deadline);
      await sleep(100);
    }
  }
  if (role === 'api') {
    let closed = 0, calls = 0;
    channel('net.server.socket').subscribe(({ socket }) => socket.once('close', () => closed++));
    const server = await servePermit({ path, pin, deadline, patch: async () => {
      calls++;
      return { status: 200, body: { apiVersion: 'v1', kind: 'ConfigMap', immutable: true,
        metadata: { namespace: 'langfuse', name: 'langfuse-events-boxp-1285',
          uid: pin.uid, resourceVersion: '2' }, data: { state: 'ready', spent: 'true' } } };
    } });
    try {
      fs.chmodSync(path, 0o660);
      fs.writeFileSync(ready, '', { flag: 'wx' });
      await waitFor(() => closed >= 2);
      assert.equal(closed, 2);
      assert.equal(calls, 1);
    } finally { await server.close(); }
  } else {
    await waitFor(() => fs.existsSync(ready));
    assert.ok(fs.lstatSync(path).isSocket());
    checkReadOnly(() => fs.writeFileSync('/ipc/new', '', { flag: 'wx' }),
      () => fs.unlinkSync(path), () => fs.renameSync(ready, path));
    const request = () => consumeOnce(pin, localPatch({ path, deadline }), 'capture');
    await request();
    await assert.rejects(request());
  }
}
if (import.meta.main) completeProbe(process.argv[2], () => probe(process.argv[2])).catch(() => { process.exitCode = 1; });
