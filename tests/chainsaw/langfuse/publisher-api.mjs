// Only called inside api-race.sh's private API. Simulate kubelet status updates
// with the fixture administrator. The publisher itself gets only test-publisher.
import assert from 'node:assert/strict';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import { startSidecar } from '../../../scripts/incident/langfuse-sidecar.mjs';
import { execFile, execFileSync } from 'node:child_process';
import { mkdirSync, symlinkSync, readFileSync, writeFileSync } from 'node:fs';
import { exchangeWhenReady, listenChannel, roleLink } from '../../../scripts/incident/langfuse-channel.mjs';
import { fixture } from './pod-fixture.mjs';
import { publicLine } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';
import { networkInterfaces } from 'node:os';
import { createPodReader, createPublisher } from '../../../scripts/incident/langfuse-api.mjs';
import { managementRouteDigest, publishRoutes, routedPeers, mountedRoutes } from '../../../scripts/incident/langfuse-peers.mjs';

assert.deepEqual(Object.keys(networkInterfaces()).sort(), ['lo','lo:1','lo:2','lo:3','lo:4','lo:5']);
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
const ips = Object.fromEntries(all.map((x,i) => [x.args.role, `192.178.1.${i+1}`]));
for (const x of [...all, replacement]) {
  for (const pod of [x.args.before, x.args.after]) {
    pod.status.podIP = ips[x.args.role];
    pod.status.podIPs = [{ ip: ips[x.args.role] }];
  }
}
try {
  all.slice(1).forEach(install);
  const inputs = all.map(x => x.args);
  const pin = JSON.parse(readFileSync('peers-pin'));
  const get = createPodReader(opts);
  const start = performance.now();
  const options = { pin, get, uid: inputs[0].before.metadata.uid, localLine: inputs[0].observed[0],
    deadline: start + 10000 };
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
  symlinkSync('..rev','manager-volume/..data');
  writeFileSync('manager-volume/..rev/ticket','BOXP-1285');
  writeFileSync('manager-volume/..rev/public',publicData);
  const routes = {};
  for (const [i,input] of inputs.entries()) {
    const { role, before } = input;
    routes[role] = await (i ? mountedRoutes : routedPeers)(i ? 'manager-volume' : 'capture-local',
      options.deadline, role, before.metadata.uid, all[i].local, ips[role]);
    assert.deepEqual(routes[role].ips, ips);
  }
  const limits = { maxRequest: 1, maxResponse: 1, timeoutMs: 3000, signalReady: true };
  const request = () => promisify(execFile)(process.execPath, [
    fileURLToPath(new URL('./permit-client.mjs', import.meta.url)), JSON.stringify(permit),
  ], { env: {}, timeout: 2500 });
  try {
    for (const [from,to] of [['transfer','store'],['manager','transfer'],['manager','restore'],['capture','manager']]) {
      const server = await listenChannel({ ...limits, ...routes[to].peer(from),
        link: roleLink(from,to,routes[to].ips) }, data => data);
      try {
        const reply = await exchangeWhenReady({ ...limits, ...routes[from].peer(to),
          link: roleLink(from,to,routes[from].ips) }, server.port, async () => {
          if (from === 'capture') await request();
          return Buffer.of(1);
        });
        assert.deepEqual(reply, Buffer.of(1));
      } finally { await server.close(); }
    }
    await assert.rejects(request());
    console.log('four routed mTLS exchanges, capture permit confirmed once across processes');
  } finally { await sidecar.close(); }
  assert.throws(() => readFileSync('capture-local'), { code: 'ENOENT' });
  assert.equal(writes, 0); // Only counts the rejected proposals above.
  console.log('four fixed Pod reads per proposal, rejected IP substitution then published and exchanged over mTLS in ms', Math.ceil(performance.now()-start));
  admin(['delete','pod','boxp-1285-restore','--grace-period=0','--force','--wait=false']);
  install(replacement);
  assert.notEqual(replacement.args.before.metadata.uid, inputs[4].before.metadata.uid);
  await assert.rejects(publishRoutes({ ...options, ip, patch, digest }));
  assert.equal(writes, 0);
  console.log('replaced Pod rejected before PATCH');
} finally { [...all,replacement].forEach(x => x.local.dispose()); }
