// Only called inside api-race.sh's private API. Simulate kubelet status updates
// with the fixture administrator. The publisher itself gets only test-publisher.
import assert from 'node:assert/strict';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import { startSidecar } from '../../../scripts/incident/langfuse-sidecar.mjs';
import { execFile, execFileSync, fork } from 'node:child_process';
import { mkdirSync, renameSync, symlinkSync, readFileSync, writeFileSync } from 'node:fs';
import { roleInputs } from '../../../scripts/incident/langfuse-startup.mjs';
import { once } from 'node:events';
import { fixture } from './pod-fixture.mjs';
import { publicLine } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { networkInterfaces } from 'node:os';
import { createPodReader, createPublisher } from '../../../scripts/incident/langfuse-api.mjs';
import { managementRouteDigest, publishRoutes } from '../../../scripts/incident/langfuse-peers.mjs';

assert.deepEqual(Object.keys(networkInterfaces()).sort(), ['lo','lo:1','lo:2','lo:3','lo:4','lo:5']);
const ns = 'codex-drive-backup';
function admin(args, input, namespace = ns) {
  const result = execFileSync('kubectl', ['--server=https://127.0.0.1:6443',
    '--certificate-authority=crt','--token=test-admin','-n',namespace,...args,'-o',args[0] === 'delete' ? 'name' : 'json'],
    { input: JSON.stringify(input) });
  if (args[0] !== 'delete') return JSON.parse(result);
}
const children = new Map();
async function launch(role, pod) {
  const { uid } = pod.metadata;
  const fields = pod.spec.containers[0].env;
  const env = Object.fromEntries(fields.map(({ name, valueFrom }) => {
    const [group, field] = valueFrom.fieldRef.fieldPath.split('.');
    return [name, pod[group][field]];
  }));
  if (role === 'manager') env.RESTIC_TEST_BINARY = process.env.RESTIC_TEST_BINARY;
  if (role === 'restore') {
    env.MINIO_TEST_BINARY = process.env.MINIO_TEST_BINARY;
    env.MINIO_TEST_SDK = process.env.MINIO_TEST_SDK;
  }
  const args = [role];
  if (role === 'capture') args.push(readFileSync('capture-pin','utf8'));
  const child = fork(new URL('./role-process.mjs', import.meta.url), args, { env, timeout: role === 'restore' ? 340000 : 30000 });
  const exit = once(child, 'exit');
  children.set(role, { child, exit });
  const [line] = await once(child, 'message', { signal: AbortSignal.timeout(5000) });
  assert.equal(line, publicLine(role, uid, Buffer.from(JSON.parse(line).cert)));
  return line;
}
async function install({ args, local }, replace = false) {
  const { role, before, stream } = args;
  const name = 'boxp-1285-' + role;
  const pod = admin(['create','-f','-'], { kind: 'Pod', apiVersion: 'v1', metadata: { name },
    spec: { nodeName: 'worker', automountServiceAccountToken: false, restartPolicy: 'Never',
      volumes: [{ name: 'peers', configMap: { name: 'boxp-1285-public-peers' } }],
      containers: [role,'boxp-1285-public'].map(name => ({ name, image: 'example.invalid/test:v1',
        ...(name === role ? roleInputs(role) : {}) })) } });
  const line = replace ? publicLine(role, pod.metadata.uid, local.cert) :
    await launch(role, { ...pod, status: before.status });
  const status = before.status;
  status.containerStatuses[1].state.terminated.message = line;
  for (const c of status.containerStatuses) Object.assign(c, {
    image: 'example.invalid/test:v1', imageID: 'example.invalid/test:v1', ready: false,
  });
  args.before = admin(['patch','pod',name,'--subresource=status','--type=merge',
    '--patch', JSON.stringify({ status })]);
  args.after = structuredClone(args.before);
  stream.filename = stream.filename.replace(stream.pod,name);
  stream.pod = name;
  args.observed = [line];
}

const opts = { serviceIP: '127.0.0.1', port: 6443, testOnly: true, ca: readFileSync('crt'),
  token: 'test-publisher' };
const all = ['capture','manager','transfer','store','restore'].map((r,i) => fixture(r,String(i+1)));
const replacement = fixture('restore','6');
const ips = Object.fromEntries(all.map((x,i) => [x.args.role, `192.178.1.${i+1}`]));
for (const x of [...all, replacement]) {
  for (const pod of [x.args.before, x.args.after]) {
    pod.status.podIP = ips[x.args.role];
    pod.status.podIPs = [{ ip: ips[x.args.role] }];
  }
}
try {
  mkdirSync('manager-volume/..initial', { recursive: true });
  writeFileSync('manager-volume/..initial/ticket','BOXP-1285');
  symlinkSync('..initial','manager-volume/..data');
  await Promise.all(all.slice(1).map(x => install(x)));
  const capture = all[0].args;
  const permitVolume = { name: 'permit', emptyDir: { medium: 'Memory', sizeLimit: '1Mi' } };
  const image = 'example.invalid/test:v1';
  const pod = admin(['create','-f','-'], { kind: 'Pod', apiVersion: 'v1',
    metadata: { generateName: 'langfuse-retention-29960717-' },
    spec: { nodeName: 'worker', automountServiceAccountToken: false, restartPolicy: 'Never',
      volumes: [permitVolume], containers: [
        { name: 'retention', image, ...roleInputs('capture') },
        { name: 'api', image, volumeMounts: [{ name: 'permit', mountPath: '/run/boxp-1285' }] },
      ] } }, 'langfuse');
  assert.equal(pod.spec.containers[0].volumeMounts[0].readOnly, true);
  assert.ok(!pod.spec.containers[1].volumeMounts[0].readOnly);
  assert.deepEqual(pod.spec.volumes, [permitVolume]);
  capture.before = admin(['patch','pod',pod.metadata.name,'--subresource=status','--type=merge',
    '--patch', JSON.stringify({ status: { podIP: ips.capture, podIPs: [{ ip: ips.capture }] } })],
    undefined, 'langfuse');
  capture.observed = [await launch('capture', capture.before)];
  const inputs = all.map(x => x.args);
  const pin = JSON.parse(readFileSync('peers-pin'));
  const get = createPodReader(opts);
  const start = performance.now();
  const options = { pin, get, uid: inputs[0].before.metadata.uid, localLine: inputs[0].observed[0],
    deadline: start + 24000 };
  let writes = 0;
  const patch = req => { writes++; return createPublisher(opts)(req); };
  const ip = ips.capture;
  const digest = managementRouteDigest(inputs.slice(1));
  assert.throws(() => managementRouteDigest(inputs.slice(1).reverse()));
  assert.throws(() => managementRouteDigest(inputs));
  const substitutedGet = async req => {
    const result = await get(req);
    if (req.path.endsWith('/boxp-1285-manager')) {
      result.body.status.podIP = '192.178.1.10';
      result.body.status.podIPs = [{ ip: '192.178.1.10' }];
    }
    return result;
  };
  await assert.rejects(publishRoutes({ ...options, get: substitutedGet, ip, digest, patch }));
  await assert.rejects(publishRoutes({ ...options, ip, digest, patch, get: async req => {
    const result = await get(req);
    if (req.path.endsWith('/boxp-1285-restore'))
      result.body.status.containerStatuses.find(c => c.name === 'boxp-1285-public').state.terminated.message =
        publicLine('restore', result.body.metadata.uid, replacement.local.cert);
    return result;
  } }));
  assert.equal(writes, 0);
  const permit = JSON.parse(readFileSync('capture-pin'));
  const sidecar = await startSidecar({ api: opts, publication: { ...options, ip, digest },
    permit, path: 'permit.sock', deadline: options.deadline });
  const confirmed = sidecar.lines;
  const publicData = admin(['get','cm','boxp-1285-public-peers']).data.public;
  assert.equal(confirmed, publicData);
  assert.equal(readFileSync('capture-local','utf8'), confirmed);
  mkdirSync('manager-volume/..rev', { recursive: true });
  symlinkSync('..rev','manager-volume/..next');
  writeFileSync('manager-volume/..rev/ticket','BOXP-1285');
  writeFileSync('manager-volume/..rev/public',publicData);
  const request = () => promisify(execFile)(process.execPath, [
    fileURLToPath(new URL('./permit-client.mjs', import.meta.url)), JSON.stringify(permit),
  ], { env: {}, timeout: 2500 });
  try {
    const { exit } = children.get('capture');
    const listeners = [...children.entries()].filter(([role]) => role !== 'capture' && role !== 'restore').map(([,c]) => c);
    // Simulate kubelet's atomic projection. No start or readiness IPC.
    renameSync('manager-volume/..next','manager-volume/..data');
    assert.deepEqual(await exit, [0,null]);
    for (const c of listeners) assert.deepEqual(await c.exit, [0,null]);
    await assert.rejects(request());
    console.log('127 synthetic events via restic and four routed mTLS links, one capture permit');
  } finally { await sidecar.close(); }
  for (const file of ['capture-local','permit.sock'])
    assert.throws(() => readFileSync(file), { code: 'ENOENT' });
  admin(['delete','pod',pod.metadata.name,'--grace-period=0','--force','--wait=false'], undefined, 'langfuse');
  assert.equal(writes, 0); // Only counts the rejected proposals above.
  console.log('four fixed Pod reads per proposal, rejected IP substitution then published and exchanged over mTLS in ms', Math.ceil(performance.now()-start));
  admin(['delete','pod','boxp-1285-restore','--grace-period=0','--force','--wait=false']);
  await install(replacement, true);
  assert.notEqual(replacement.args.before.metadata.uid, inputs[4].before.metadata.uid);
  await assert.rejects(publishRoutes({ ...options, ip, patch, digest }));
  assert.equal(writes, 0);
  assert.ok(performance.now() < options.deadline);
  console.log('replaced Pod rejected before PATCH');
  assert.deepEqual(await children.get('restore').exit, [0,null]);
  console.log('five roles exited without a stop command; supervised MinIO verified and removed');
} finally {
  for (const { child } of children.values()) if (child.exitCode === null) child.kill();
  await Promise.allSettled([...children.values()].map(c => c.exit));
  [...all,replacement].forEach(x => x.local.dispose());
}
