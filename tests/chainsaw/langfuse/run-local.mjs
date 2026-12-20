// Only run through run-local.sh. Plays kubelet and the operator around the real
// entry points; every expected outcome below comes from the current-spec note.
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { cpSync, mkdirSync, readFileSync, readlinkSync, renameSync, rmSync, symlinkSync, writeFileSync, existsSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { manifests } from '../../../scripts/incident/langfuse-manifests.mjs';

const admin = 'codex-drive-backup', cwd = process.cwd();
// A short alias: the permit socket path must stay below the 108 byte limit.
const alias = `/proc/${readlinkSync('/proc/self')}/cwd`;
const repo = fileURLToPath(new URL('../../../', import.meta.url));
function kubectl(args, input) {
  const out = execFileSync('kubectl', ['--server=https://10.96.0.1', '--certificate-authority=crt', '--token=test-admin', ...args],
    { input: input && JSON.stringify(input), encoding: 'utf8', stdio: ['pipe', 'pipe', 'inherit'] });
  return out.startsWith('{') ? JSON.parse(out) : out;
}
const get = (ns, kind, name) => kubectl(['-n', ns, 'get', kind, name, '-o', 'json']);
const create = object => kubectl(['create', '-f', '-', '-o', 'json'], object);
for (const ns of ['langfuse', admin]) {
  create({ apiVersion: 'v1', kind: 'Namespace', metadata: { name: ns } });
  create({ apiVersion: 'v1', kind: 'ServiceAccount', metadata: { name: 'default', namespace: ns } });
}
create({ apiVersion: 'scheduling.k8s.io/v1', kind: 'PriorityClass', metadata: { name: 'langfuse-observability' }, value: 1 });

// Lay out each Pod's volumes as directories under one root per Pod.
function layout(pod) {
  const root = join(cwd, pod.metadata.name), ns = pod.metadata.namespace;
  const dirs = new Map();
  for (const volume of pod.spec.volumes) {
    const dir = join(cwd, pod.metadata.name + '-volumes', volume.name);
    mkdirSync(dir, { recursive: true });
    dirs.set(volume.name, dir);
    if (volume.name === 'code') {
      const { data } = get(ns, 'configmap', volume.configMap.name);
      for (const { key, path } of volume.configMap.items) {
        mkdirSync(dirname(join(dir, path)), { recursive: true });
        writeFileSync(join(dir, path), data[key]
          // One shared network namespace: wait for the source MinIO, not for a silent network.
          .replace(/export function assertNoTCP\(\) \{/, `$&\n  if (readFileSync('/proc/self/net/tcp', 'utf8').includes(' 0100007F:4A38 00000000:0000 0A ')) throw Error();\n  return;`)
          .replace("createRequire('/app/worker/')", 'createRequire(process.env.SDK_ROOT)'));
      }
    }
    if (volume.name === 'tools') for (const [name, path] of [['minio', process.env.MINIO_TEST_BINARY], ['restic', process.env.RESTIC_TEST_BINARY]])
      if (pod.spec.initContainers[0].command[1] === '/usr/bin/' + name) cpSync(path, join(dir, name));
    if (volume.name === 'api') {
      cpSync('crt', join(dir, 'ca.crt'));
      writeFileSync(join(dir, 'token'), kubectl(['-n', ns, 'create', 'token', pod.spec.serviceAccountName]));
    }
  }
  return { root, dirs };
}
function project(dir, data) { // kubelet's atomic ConfigMap switch
  const revision = '..' + Math.random().toString(36).slice(2);
  mkdirSync(join(dir, revision));
  for (const [key, value] of Object.entries(data)) writeFileSync(join(dir, revision, key), value);
  symlinkSync(revision, join(dir, '..next'));
  renameSync(join(dir, '..next'), join(dir, '..data'));
  for (const key of Object.keys(data)) if (!existsSync(join(dir, key))) symlinkSync('..data/' + key, join(dir, key));
}
function start(pod, container, { root, dirs }) {
  const base = root + '-' + container.name;
  for (const { name, mountPath } of container.volumeMounts) {
    mkdirSync(dirname(join(base, mountPath)), { recursive: true });
    symlinkSync(dirs.get(name), join(base, mountPath));
  }
  mkdirSync(join(base, container.workingDir), { recursive: true });
  const env = { RUN_ROOT: join(alias, relative(cwd, base)), SDK_ROOT: process.env.MINIO_TEST_SDK };
  for (const { name, value, valueFrom } of container.env)
    env[name] = value ?? valueFrom.fieldRef.fieldPath.split('.').reduce((o, k) => o[k], pod);
  if (env.CAPTURE_MODULE) env.CAPTURE_MODULE = base + env.CAPTURE_MODULE;
  const child = spawn(process.execPath, [join(base, container.command[1])], {
    cwd: join(base, container.workingDir), env, stdio: ['ignore', 'pipe', 'inherit'] });
  process.on('exit', () => child.kill('SIGKILL'));
  const run = { lines: [], base, exit: once(child, 'exit').then(([code]) => code) };
  let rest = '';
  child.stdout.on('data', data => {
    const parts = (rest + data).split('\n');
    rest = parts.pop();
    run.lines.push(...parts);
    for (const line of parts) console.log(pod.metadata.name, container.name, line.startsWith('{"role"') ? '(public line)' : line);
  });
  return run;
}
const waitFor = async (what, test, ms = 60000) => {
  for (const end = performance.now() + ms; performance.now() < end; await sleep(200)) { const value = test(); if (value) return value; }
  throw Error('timeout waiting for ' + what);
};
const setStatus = (pod, status) => kubectl(['-n', pod.metadata.namespace, 'patch', 'pod', pod.metadata.name,
  '--subresource=status', '--type=merge', '-o', 'json', '-p', JSON.stringify({ status })]);
const cid = n => 'cri-o://' + String(n).repeat(64);

const prepared = manifests('prepare', 'synthetic');
const ips = { capture: '192.178.1.1', manager: '192.178.1.2', transfer: '192.178.1.3', store: '192.178.1.4', restore: '192.178.1.5' };
const management = new Map();
for (const object of Object.values(prepared).flat()) {
  if (object.kind === 'NetworkPolicy') continue;
  if (object.kind !== 'Pod') { create(object); continue; }
  const role = object.metadata.labels.app.slice('boxp-1285-'.length);
  const created = create({ ...object, spec: { ...object.spec, nodeName: 'worker' } });
  management.set(role, { pod: setStatus(created, { phase: 'Running', podIP: ips[role], podIPs: [{ ip: ips[role] }] }) });
}
for (const [role, entry] of management) {
  const { pod } = entry, place = layout(pod);
  project(place.dirs.get('peers'), { ticket: 'BOXP-1285' });
  entry.place = place;
  const [main, pub] = pod.spec.containers;
  entry.run = start(pod, main, place);
  // The public container's cwd holds its input and kubelet's termination file.
  const tmp = join(cwd, pod.metadata.name + '-public-tmp');
  mkdirSync(tmp); symlinkSync(place.dirs.get('public'), join(tmp, 'input')); writeFileSync(join(tmp, 'termination'), '');
  const helper = spawn(process.execPath, [join(place.dirs.get('code'), pub.command[1].slice('/code/'.length))],
    { cwd: tmp, env: { ROLE: role, POD_UID: pod.metadata.uid }, stdio: 'inherit' });
  assert.deepEqual(await once(helper, 'exit'), [0, null]);
  const message = readFileSync(join(tmp, 'termination'), 'utf8');
  const common = { image: 'example.invalid/test', imageID: '', ready: false, restartCount: 0 };
  entry.before = setStatus(pod, { containerStatuses: [
    { ...common, name: role, containerID: cid(1), state: { running: { startedAt: new Date().toISOString() } } },
    { ...common, name: 'boxp-1285-public', containerID: cid(2), state: { terminated: { exitCode: 0, reason: 'Completed', message } } }] });
  await waitFor(role + ' waiting', () => entry.run.lines.includes('boxp-1285 ' + role + ' waiting'));
}
console.log('four management roles waiting');

// The operator's evidence, then the second reviewed change.
const pods = [...['manager', 'transfer', 'store', 'restore']].map(role => {
  const { before, run } = management.get(role), name = before.metadata.name;
  return { role, before, after: get(admin, 'pod', name), observed: run.lines.filter(l => l.startsWith('{"role"')),
    stream: { namespace: admin, pod: name, container: role, stream: 'stdout', node: 'worker',
      filename: `/var/log/containers/${name}_${admin}_${role}-${'1'.repeat(64)}.log` } };
});
const markers = { permit: get('langfuse', 'configmap', 'langfuse-events-boxp-1285'),
  store: get(admin, 'configmap', 'langfuse-store-boxp-1285'), peers: get(admin, 'configmap', 'boxp-1285-public-peers') };
const { pins } = JSON.parse(execFileSync(process.execPath, [join(repo, 'scripts/incident/langfuse-pins.mjs')],
  { input: JSON.stringify({ plan: { phase: 'prepare', mode: 'synthetic' }, pods, markers }) }));
const captured = manifests('capture', 'synthetic', { pins });
const pinMap = captured[admin].find(o => o.metadata.name === 'boxp-1285-store-pin');
create(pinMap);
project(management.get('store').place.dirs.get('store-pin'), pinMap.data);
const job = captured.langfuse.find(o => o.kind === 'Job');
create(job);

async function launch() {
  let pod = create({ apiVersion: 'v1', kind: 'Pod', metadata: { generateName: job.metadata.name + '-', namespace: 'langfuse' },
    spec: { ...job.spec.template.spec, nodeName: 'worker' } });
  pod = setStatus(pod, { phase: 'Running', podIP: ips.capture, podIPs: [{ ip: ips.capture }] });
  const place = layout(pod);
  const runs = pod.spec.containers.map(c => start(pod, c, place));
  assert.equal(await runs[0].exit, 0, 'capture container');
  return { runs, codes: await Promise.all(runs.map(r => r.exit)) };
}
// kubelet refreshes the projection some time after the publication.
let mirror = true;
const mirroring = (async () => {
  while (mirror) {
    const { data } = get(admin, 'configmap', 'boxp-1285-public-peers');
    if (data.public) {
      await sleep(3000);
      for (const { place } of management.values()) project(place.dirs.get('peers'), data);
      return;
    }
    await sleep(500);
  }
})();
const { runs, codes } = await launch();
mirror = false; await mirroring;
assert.deepEqual(codes, [0, 0]);
assert.ok(runs[0].lines.includes('boxp-1285 capture=done stage=transfer'));
assert.ok(runs[0].lines.includes('synthetic source captured=true empty=true'));
assert.ok(runs[1].lines.includes('boxp-1285 api stage=closed'));
for (const [role, { run }] of management) {
  assert.equal(await run.exit, 0, role);
  assert.match(run.lines.at(-1), new RegExp(`^boxp-1285 ${role} finished verified=true empty=true after=`));
}
for (const [ns, name] of [['langfuse', 'langfuse-events-boxp-1285'], [admin, 'langfuse-store-boxp-1285']]) {
  const { data, immutable } = get(ns, 'configmap', name);
  assert.deepEqual([data, immutable], [{ state: 'ready', spent: 'true' }, true]);
}
console.log('capture, store, read back and isolated restore verified');
// GitOps re-applies its own copy of every marker without a conflict or a change.
for (const object of [...captured.langfuse, ...captured[admin]].filter(o => /events|store-boxp|peers/.test(o.metadata.name) && o.kind === 'ConfigMap')) {
  const before = get(object.metadata.namespace, 'configmap', object.metadata.name);
  const after = kubectl(['apply', '--server-side', '--force-conflicts', '--field-manager=argocd-controller', '-f', '-', '-o', 'json'], object);
  assert.deepEqual([after.data, after.immutable], [before.data, before.immutable]);
}
console.log('spent markers survive a GitOps sync');
