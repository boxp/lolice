// Only called inside api-race.sh's private API. Simulate kubelet status updates
// with the fixture administrator. The publisher itself gets only test-publisher.
import { createHash } from 'node:crypto';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync, writeFileSync } from 'node:fs';
import { exchange, listenChannel } from '../../../scripts/incident/langfuse-channel.mjs';
import { fixture } from './pod-fixture.mjs';
import { publicLine } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { createPodReader, createPublisher } from '../../../scripts/incident/langfuse-api.mjs';
import { packPublic, projectedPeers, managementDigest, publishPinned } from '../../../scripts/incident/langfuse-peers.mjs';

const ns = 'codex-drive-backup';
function admin(args, input) {
  const result = execFileSync('kubectl', ['--server=https://127.0.0.1:6443',
    '--certificate-authority=crt','--token=test-admin','-n',ns,...args,'-o',args[0] === 'delete' ? 'name' : 'json'],
    { input: JSON.stringify(input) });
  if (args[0] !== 'delete') return JSON.parse(result);
}
function install({ args, local }) {
  const { role, before, stream } = args;
  const name = 'boxp-1285-' + role;
  const pod = admin(['create','-f','-'], { kind: 'Pod', apiVersion: 'v1', metadata: { name },
    spec: { nodeName: 'worker', automountServiceAccountToken: false, restartPolicy: 'Never',
      containers: [role,'boxp-1285-public'].map(name => ({ name, image: 'example.invalid/test:v1' })) } });
  const line = publicLine(role, pod.metadata.uid, local.cert);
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
try {
  all.slice(1).forEach(install);
  const inputs = all.map(x => x.args);
  const lines = packPublic(inputs);
  const pin = JSON.parse(readFileSync('peers-pin'));
  const get = createPodReader(opts);
  const start = performance.now();
  const options = { pin, get, uid: inputs[0].before.metadata.uid, localLine: inputs[0].observed[0],
    deadline: start + 10000 };
  let writes = 0;
  const patch = req => { writes++; return createPublisher(opts)(req); };
  const digest = managementDigest(inputs.slice(1));
  assert.equal(digest, createHash('sha256').update(lines.split('\n').slice(1).join('\n')).digest('hex'));
  assert.throws(() => managementDigest(inputs.slice(1).reverse()));
  assert.throws(() => managementDigest(inputs));
  const spoof = publicLine('restore', inputs[4].before.metadata.uid, replacement.local.cert);
  await assert.rejects(publishPinned({ ...options, patch,
    digest: createHash('sha256').update(lines.split('\n').slice(1,4).concat(spoof).join('\n')).digest('hex') }));
  await assert.rejects(publishPinned({ ...options, patch, digest, localLine: lines }));
  assert.equal(writes, 0);
  const confirmed = await publishPinned({ ...options, patch, digest });
  assert.equal(confirmed, lines);
  writeFileSync('capture-local', confirmed, { flag: 'wx' });
  writeFileSync('manager-volume', admin(['get','cm','boxp-1285-public-peers']).data.public, { flag: 'wx' });
  const [capture, manager] = await Promise.all(['capture-local','manager-volume'].map((file,i) =>
    projectedPeers(file, options.deadline, inputs[i].role, inputs[i].before.metadata.uid, all[i].local)));
  const limits = { maxRequest: 1, maxResponse: 1, timeoutMs: 1000 };
  const server = await listenChannel({ ...limits, ...manager('capture') }, data => data);
  try {
    assert.deepEqual(await exchange({ ...limits, ...capture('manager') }, server.port, Buffer.of(1)), Buffer.of(1));
  } finally { await server.close(); }
  assert.equal(writes, 1);
  console.log('four fixed Pod reads per proposal, rejected spoof then published and exchanged over mTLS in ms', Math.ceil(performance.now()-start));
  admin(['delete','pod','boxp-1285-restore','--grace-period=0','--force','--wait=false']);
  install(replacement);
  assert.notEqual(replacement.args.before.metadata.uid, inputs[4].before.metadata.uid);
  await assert.rejects(publishPinned({ ...options, patch, digest }));
  assert.equal(writes, 1);
  console.log('replaced Pod rejected before PATCH');
} finally { [...all,replacement].forEach(x => x.local.dispose()); }
