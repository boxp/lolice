// BOXP-1285. Single source of the temporary cluster objects. Emits JSON only;
// tests/chainsaw/langfuse/run-config.bb writes and verifies the committed YAML.
//   prepare: access, markers, policies and the four waiting management Pods
//   capture: adds the reviewed pins and the one capture launch
//   restore: after the service capture, only the closed restore Pod
//   withdrawn: nothing
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { posix } from 'node:path';
import { fileURLToPath } from 'node:url';
import { temporaryAccess } from './langfuse-access.mjs';
import { oauthProjection, runPolicies } from './langfuse-routes.mjs';
import { roleInputs } from './langfuse-startup.mjs';
import { maxBody, maxObjects } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

const admin = 'codex-drive-backup', source = 'langfuse';
const repo = new URL('../../', import.meta.url);
const worker = 'docker.io/langfuse/langfuse-worker:4.99.0@sha256:04f55e1f702e55c7eef32fe8a1652448114cf7961964a0ac7f392f6ac1d0a3db';
const minio = 'cgr.dev/chainguard/minio:latest@sha256:a9e0dbb756a51d4fdbf529f1b8918ef497578517cb964d9a1c57ab7978dacd4a';
const restic = 'docker.io/restic/restic:0.20.0@sha256:93999df80d4ac6cb148e82d2ef1fe6a81996f17ff535e772723538211b31555a';
const restricted = { allowPrivilegeEscalation: false, readOnlyRootFilesystem: true, capabilities: { drop: ['ALL'] } };
const resources = (cpu, memory, maxCpu, maxMemory) =>
  ({ requests: { cpu, memory }, limits: { cpu: maxCpu, memory: maxMemory } });
const memory = (name, sizeLimit) => ({ name, emptyDir: { medium: 'Memory', sizeLimit } });
const mount = (name, mountPath, readOnly) => ({ name, mountPath, ...(readOnly && { readOnly }) });
const configMap = (namespace, name, data, immutable) =>
  ({ apiVersion: 'v1', kind: 'ConfigMap', metadata: { name, namespace }, ...(immutable && { immutable }), data });

// Follow the static imports from the entry points, so nothing unused is shipped.
function closure(entries) {
  const files = new Map(), queue = [...entries];
  while (queue.length) {
    const path = queue.pop();
    if (files.has(path)) continue;
    const text = readFileSync(new URL(path, repo), 'utf8');
    files.set(path, text);
    for (const [, target] of text.matchAll(/from '(\.[^']+)'/g)) queue.push(posix.join(posix.dirname(path), target));
  }
  return new Map([...files].sort());
}
const incident = name => 'scripts/incident/langfuse-' + name + '.mjs';
const bundles = {
  [admin]: closure([incident('role-main'), incident('restore-pod'), 'argoproj/langfuse/files/langfuse-public.mjs']),
  [source]: closure([incident('capture'), incident('capture-api'), incident('synthetic-source'),
    'argoproj/langfuse/files/retention.mjs']),
};
const codeData = namespace => Object.fromEntries([...bundles[namespace]].map(([path, text]) => [posix.basename(path), text]));
// Both maps are immutable. Only the hourly launch reads the capture side, so a change
// there ships under a new name. The management side keeps its name: renaming it would
// replace the waiting Pods.
const codeName = namespace => namespace === source ? 'boxp-1285-code-' +
  createHash('sha256').update(JSON.stringify(Object.entries(codeData(source)).sort())).digest('hex').slice(0, 10) :
  'boxp-1285-code';
const code = namespace => configMap(namespace, codeName(namespace), codeData(namespace), true);
const peers = () => configMap(admin, 'boxp-1285-public-peers', { ticket: 'BOXP-1285' });
const codeVolume = namespace => ({ name: 'code', configMap: { name: codeName(namespace),
  items: [...bundles[namespace].keys()].map(path => ({ key: posix.basename(path), path })) } });

const podSecurity = { runAsNonRoot: true, runAsUser: 65532, runAsGroup: 65532, fsGroup: 65532,
  seccompProfile: { type: 'RuntimeDefault' } };
const nodes = { nodeAffinity: { requiredDuringSchedulingIgnoredDuringExecution: { nodeSelectorTerms: [{ matchExpressions: [
  { key: 'kubernetes.io/arch', operator: 'In', values: ['amd64'] },
  { key: 'kubernetes.io/hostname', operator: 'NotIn', values: ['golyat-4'] }] }] } } };
// Same placement rule as the existing holders of the Drive and restic secrets.
const apart = { podAntiAffinity: { requiredDuringSchedulingIgnoredDuringExecution: [{
  topologyKey: 'kubernetes.io/hostname', namespaces: ['codex-workspace'],
  labelSelector: { matchLabels: { app: 'codex-workspace' } } }] } };
const stage = (tool, image) => ({ name: 'stage', image, command: [tool === 'minio' ? '/usr/bin/cp' : '/bin/cp',
  '/usr/bin/' + tool, '/tools/' + tool], securityContext: restricted,
  resources: resources('10m', '64Mi', '200m', '256Mi'), volumeMounts: [mount('tools', '/tools')] });
// A short-lived token and the cluster CA, mounted in one container only.
const apiVolume = { name: 'api', projected: { defaultMode: 0o440, sources: [
  { serviceAccountToken: { path: 'token', expirationSeconds: 3600 } },
  { configMap: { name: 'kube-root-ca.crt', items: [{ key: 'ca.crt', path: 'ca.crt' }] } }] } };
const node = path => ['node', '/code/' + path];
// The store's pin is synced by another Application, in no fixed order. The launch waits for it.
const settleSeconds = 600;

const shape = { // main container limits, memory work area, staged binary
  manager: { memory: '2Gi', work: '640Mi', tool: ['restic', restic] },
  transfer: { memory: '768Mi', work: '1Mi' },
  store: { memory: '1Gi', work: '1Mi' },
  restore: { memory: '2Gi', work: '768Mi', tool: ['minio', minio] },
};

function managementPod(role, mode, pins) {
  const service = mode === 'service', { tool, ...size } = shape[role];
  const { env, volumeMounts } = roleInputs(role);
  const volumes = [codeVolume(admin), { name: 'peers', configMap: { name: 'boxp-1285-public-peers' } },
    memory('public', '1Mi'), memory('work', size.work)];
  const main = { name: role, image: worker, workingDir: '/work', command: node(incident('role-main')),
    env: [...env, { name: 'ROLE', value: role }, { name: 'MODE', value: mode }],
    resources: resources('50m', '128Mi', '1', size.memory), securityContext: restricted,
    volumeMounts: [...volumeMounts, mount('code', '/code', true), mount('public', '/run/public'), mount('work', '/work')] };
  const add = (volume, path) => { volumes.push(volume); main.volumeMounts.push(mount(volume.name, path, true)); };
  if (tool) { volumes.push(memory('tools', '192Mi')); main.volumeMounts.push(mount('tools', '/tools', true)); }
  if (role === 'store') {
    add(apiVolume, '/run/api');
    add({ name: 'store-pin', configMap: { name: 'boxp-1285-store-pin', optional: true } }, '/run/store-pin');
    if (service) {
      const { volume, mount: auth } = oauthProjection(admin, 'boxp-1285-store');
      volumes.push(volume); main.volumeMounts.push(auth);
      main.env.push({ name: 'DRIVE_PINS', value: JSON.stringify(pins) });
    }
  }
  if (role === 'manager' && service) add({ name: 'restic-key', secret: { secretName: 'drive-backup-restic',
    defaultMode: 0o440, items: [{ key: 'password', path: 'password' }] } }, '/run/restic');
  return { apiVersion: 'v1', kind: 'Pod',
    metadata: { name: 'boxp-1285-' + role, namespace: admin, labels: { app: 'boxp-1285-' + role } },
    spec: {
      // The capture starts after this Pod, so its memory is gone within 48 h of the capture.
      activeDeadlineSeconds: role === 'restore' && service ? 172800 : 25200,
      automountServiceAccountToken: false, enableServiceLinks: false, restartPolicy: 'Never',
      ...(role === 'store' && { serviceAccountName: 'boxp-1285-store' }),
      affinity: { ...nodes, ...apart }, securityContext: podSecurity,
      ...(tool && { initContainers: [stage(...tool)] }),
      containers: [main, { name: 'boxp-1285-public', image: worker, workingDir: '/tmp',
        command: node('argoproj/langfuse/files/langfuse-public.mjs'),
        env: [{ name: 'ROLE', value: role }, env.find(e => e.name === 'POD_UID')],
        resources: resources('10m', '48Mi', '200m', '128Mi'), securityContext: restricted,
        terminationMessagePath: '/tmp/termination', terminationMessagePolicy: 'File',
        volumeMounts: [mount('code', '/code', true), mount('public', '/tmp/input', true)] }],
      volumes } };
}

// Added to the hourly audit's Pod: one observer module and one API container.
export function capturePod(mode, { permit, peers, digest }) {
  const { env, volumeMounts } = roleInputs('capture');
  const value = (name, v) => ({ name, value: typeof v === 'string' ? v : JSON.stringify(v) });
  return {
    main: { env: [...env, value('CAPTURE_MODULE', '/code/' + incident('capture')), value('CAPTURE_MODE', mode),
      value('CAPTURE_PERMIT', permit), value('RETENTION_SCAN_OBJECTS', String(maxObjects)),
      value('RETENTION_SCAN_MIB', String(maxBody / 1024 ** 2))],
    volumeMounts: [...volumeMounts, mount('code', '/code', true), mount('handoff', '/run/handoff')] },
    api: { name: 'api', image: worker, workingDir: '/tmp', command: node(incident('capture-api')),
      env: [...env.filter(e => ['POD_UID', 'POD_IP'].includes(e.name)), value('CAPTURE_PERMIT', permit),
        value('CAPTURE_PEERS', peers), value('CAPTURE_DIGEST', digest)],
      resources: resources('10m', '64Mi', '200m', '192Mi'), securityContext: restricted,
      volumeMounts: [mount('code', '/code', true), mount('handoff', '/run/handoff', true),
        mount('permit', '/run/boxp-1285'), mount('api', '/run/api', true)] },
    volumes: [codeVolume(source), memory('handoff', '1Mi'), memory('permit', '1Mi'), apiVolume],
    pod: { serviceAccountName: 'boxp-1285-capture', automountServiceAccountToken: false,
      enableServiceLinks: false, securityContext: podSecurity },
  };
}

function syntheticJob(pins) {
  const { main, api, volumes, pod } = capturePod('synthetic', pins);
  return { apiVersion: 'batch/v1', kind: 'Job', metadata: { name: 'langfuse-retention-00001285', namespace: source },
    spec: { backoffLimit: 0, activeDeadlineSeconds: settleSeconds + 900, template: {
      metadata: { labels: { app: 'boxp-1285-capture' } },
      spec: { ...pod, priorityClassName: 'langfuse-observability', restartPolicy: 'Never', affinity: nodes,
        initContainers: [stage('minio', minio), { name: 'settle', image: worker, command: ['node', '-e', `setTimeout(() => {}, ${settleSeconds * 1000})`],
          securityContext: restricted, resources: resources('10m', '48Mi', '200m', '128Mi') }],
        containers: [{ name: 'retention', image: worker, workingDir: '/work', command: node(incident('synthetic-source')),
          ...main, env: [...main.env, { name: 'SYNTHETIC_MARKER', value: 'BOXP428SYNTH' },
            { name: 'SYNTHETIC_CONTROL_MARKER', value: 'BOXP428CTRL' }, { name: 'RETENTION_DAYS', value: '30' },
            // About the size of the production set during the capture window.
            { name: 'RAW_EVENT_DAYS', value: '1' }, { name: 'SOURCE_OBJECTS', value: '280' },
            { name: 'SOURCE_BYTES', value: '245760' }],
          resources: resources('50m', '256Mi', '1', '1536Mi'), securityContext: restricted,
          volumeMounts: [...main.volumeMounts, mount('tools', '/tools', true), mount('work', '/work')] }, api],
        volumes: [...volumes, memory('tools', '192Mi'), memory('work', '512Mi')] } } } };
}

// Strategic merge patch for the hourly audit. It keeps its schedule, command, secrets
// and exit code; only a passing hour with the unspent marker goes on to capture.
export function retentionPatch(pins) {
  const { main, api, volumes, pod } = capturePod('service', pins);
  return { apiVersion: 'batch/v1', kind: 'CronJob', metadata: { name: 'langfuse-retention' },
    spec: { jobTemplate: { spec: { template: {
      metadata: { labels: { app: 'boxp-1285-capture' } },
      spec: { ...pod, containers: [{ name: 'retention', image: worker, ...main,
        // The audit's own limits are too small for one in-memory generation.
        resources: resources('50m', '256Mi', '1', '768Mi') }, api], volumes },
    } } } } };
}

const phases = { prepare: ['synthetic', 'service'], capture: ['synthetic', 'service'],
  restore: ['service'], withdrawn: ['synthetic', 'service'] };
const split = all => Object.fromEntries([admin, source].map(ns => [ns, all.filter(o => o.metadata.namespace === ns)]));

// After the capture, whatever its result: no access, marker, secret or route is left,
// only the restore Pod that still has to observe the expiry. It accepts nothing more.
function observation() {
  const closed = runPolicies('synthetic').find(p => p.metadata.name === 'boxp-1285-restore');
  closed.metadata.annotations = { 'argocd.argoproj.io/sync-wave': '-1' };
  closed.spec.ingress = [{ action: 'Deny' }];
  closed.spec.egress = [{ action: 'Deny' }];
  return [closed, code(admin), peers(), managementPod('restore', 'service')];
}

export function manifests(phase, mode, { drive, pins } = {}) {
  const open = ['prepare', 'capture'].includes(phase);
  if (!phases[phase]?.includes(mode) || (open && mode === 'service') !== Boolean(drive) ||
      (phase === 'capture') !== Boolean(pins)) throw Error('invalid plan');
  if (!open) return split(phase === 'restore' ? observation() : []);
  const { accounts, roles, bindings } = temporaryAccess();
  const policies = runPolicies(mode, drive);
  // Deny rules exist before the Pods they select, and are pruned after them.
  for (const { metadata } of policies) metadata.annotations = { 'argocd.argoproj.io/sync-wave': '-1' };
  const all = [...policies, ...accounts, ...roles, ...bindings, code(admin), code(source),
    configMap(source, 'langfuse-events-boxp-1285', { state: 'ready' }),
    configMap(admin, 'langfuse-store-boxp-1285', { state: 'ready' }),
    peers(),
    ...['manager', 'transfer', 'store', 'restore'].map(role => managementPod(role, mode, drive))];
  if (pins) {
    all.push(configMap(admin, 'boxp-1285-store-pin', { pin: JSON.stringify(pins.store) }, true));
    if (mode === 'synthetic') all.push(syntheticJob(pins));
  }
  return split(all);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const plan = JSON.parse(readFileSync(new URL('docs/project_docs/BOXP-1285/run.json', repo), 'utf8'));
  // resources and patch as the plan says; sample is never committed, only test-built.
  const service = plan.phase === 'capture' && plan.mode === 'service';
  const unused = { uid: '00000000-0000-0000-0000-000000000000', resourceVersion: '0' };
  console.log(JSON.stringify({ resources: manifests(plan.phase, plan.mode, plan), patch: service ? retentionPatch(plan.pins) : null,
    sample: retentionPatch({ permit: unused, peers: unused, digest: '0'.repeat(64) }) }));
}
