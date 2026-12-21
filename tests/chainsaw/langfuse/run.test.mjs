import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, readdirSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { manifests, capturePod, retentionPatch } from '../../../scripts/incident/langfuse-manifests.mjs';
import { prepare } from '../../../scripts/incident/langfuse-capture.mjs';
import { inspectDrive } from '../../../scripts/incident/langfuse-direct.mjs';

const admin = 'codex-drive-backup';
const drive = { 'oauth2.googleapis.com': '142.250.1.1', 'www.googleapis.com': '142.250.1.2' };
const version = n => ({ uid: '00000000-0000-0000-0000-00000000000' + n, resourceVersion: String(n) });
const pins = { permit: version(1), store: version(2), peers: version(3), digest: 'a'.repeat(64) };
const flat = plan => Object.values(plan).flat();
const podSpecs = plan => flat(plan).filter(o => ['Pod', 'Job'].includes(o.kind))
  .map(o => o.kind === 'Pod' ? o.spec : o.spec.template.spec);

test('rehearsal objects carry no existing secret or production destination', () => {
  const plan = manifests('capture', 'synthetic', { pins });
  const code = flat(plan).filter(o => o.kind !== 'ConfigMap');
  const found = JSON.stringify(code).match(/secretKeyRef|"secret"|drive-backup-(?:client|token|restic)|langfuse-secrets|app == 'langfuse-/);
  assert.equal(found, null);
  assert.equal(code.filter(o => o.kind === 'Job').length, 1);
  assert.equal(podSpecs(plan).length, 5);
});

test('service secrets reach one container each, tokens two containers in total', () => {
  const plan = manifests('capture', 'service', { drive, pins });
  const holders = { drive: [], restic: [], token: [] };
  for (const spec of podSpecs(plan)) {
    assert.equal(spec.automountServiceAccountToken, false);
    const kind = volume => volume.name === 'drive-auth' ? 'drive' : volume.name === 'restic-key' ? 'restic' :
      volume.name === 'api' ? 'token' : undefined;
    for (const c of [...spec.initContainers ?? [], ...spec.containers]) for (const m of c.volumeMounts) {
      const name = kind(spec.volumes.find(v => v.name === m.name));
      if (name) { assert.equal(m.readOnly, true); holders[name].push(c.name); }
    }
    assert.doesNotMatch(JSON.stringify(spec), /secretKeyRef/);
  }
  assert.deepEqual(holders, { drive: ['store'], restic: ['manager'], token: ['store'] });
  const { main, api } = capturePod('service', pins);
  assert.deepEqual(main.volumeMounts.filter(m => m.name === 'permit'), [{ name: 'permit', mountPath: '/run/boxp-1285', readOnly: true }]);
  assert.ok(!main.volumeMounts.some(m => m.name === 'api'));
  assert.ok(api.volumeMounts.find(m => m.name === 'api').readOnly);
  assert.ok(api.volumeMounts.find(m => m.name === 'handoff').readOnly);
  const secrets = JSON.stringify(podSpecs(plan)).match(/(?<="(?:name|secretName)":")drive-backup-[a-z]+/g);
  assert.deepEqual(secrets.sort(), ['drive-backup-client', 'drive-backup-restic', 'drive-backup-token']);
});

test('restore memory is gone within 48 h of any capture, and nothing restarts', () => {
  for (const [mode, options] of [['synthetic', {}], ['service', { drive }]]) for (const spec of podSpecs(manifests('prepare', mode, options))) {
    assert.ok(spec.activeDeadlineSeconds <= 48 * 3600);
    assert.equal(spec.restartPolicy, 'Never');
    assert.ok(spec.volumes.every(v => !v.persistentVolumeClaim && !v.hostPath && (!v.emptyDir || v.emptyDir.medium === 'Memory')));
  }
});

test('only the hourly audit gains its own dependencies; every policy still ends in deny', () => {
  const policy = (mode, options) => manifests('prepare', mode, options).langfuse.find(o => o.kind === 'NetworkPolicy').spec;
  const selectors = ({ egress }) => egress.map(r => [r.protocol, r.destination?.selector ?? r.destination?.nets?.length, r.destination?.ports?.[0]]);
  const common = [['TCP', "app == 'boxp-1285-manager'", 8443], ['TCP', 1, 443], ['TCP', 3, 6443], [undefined, undefined, undefined]];
  assert.deepEqual(selectors(policy('synthetic')), common);
  assert.deepEqual(selectors(policy('service', { drive })), [['UDP', "k8s-app == 'kube-dns'", 53], ['TCP', "k8s-app == 'kube-dns'", 53],
    ['TCP', "app == 'langfuse-web'", 3000], ['TCP', "app == 'langfuse-clickhouse'", 8123], ['TCP', "app == 'langfuse-minio'", 9000], ...common]);
  for (const o of flat(manifests('prepare', 'service', { drive })).filter(o => o.kind === 'NetworkPolicy'))
    assert.deepEqual([o.spec.ingress.at(-1), o.spec.egress.at(-1)], [{ action: 'Deny' }, { action: 'Deny' }]);
});

test('a plan cannot mix modes or omit its reviewed inputs', () => {
  for (const args of [['prepare', 'service'], ['prepare', 'synthetic', { drive }], ['capture', 'synthetic'],
    ['prepare', 'synthetic', { pins }], ['withdraw', 'synthetic'], ['prepare', 'other'],
    ['restore', 'synthetic'], ['restore', 'service', { pins }], ['withdrawn', 'synthetic', { pins }]])
    assert.throws(() => manifests(...args), /invalid plan/);
});

test('an unsuitable hour publishes nothing and reports a skip', async () => {
  const sdk = { S3Client: class {}, ListObjectsV2Command: class {}, GetObjectCommand: class {} };
  const passing = { retention_days: 30, raw_event_days: 1, lifecycle: ['events/:1d'], scan_limit_reached: false,
    audit: { s3: { objects: 1, oldest_age_hours: 1, truncated: false }, marker_objects_s3: { matches: 0, scanned: 1, unscanned: 0 },
      marker_rows_ch: 0, control_rows_ch: 0 } };
  const unscanned = structuredClone(passing);
  unscanned.audit.marker_objects_s3 = { matches: 0, scanned: 0, unscanned: 1 };
  const at = text => () => Date.parse('2026-12-21T' + text + 'Z');
  for (const [report, failed, now, elapsed, stage] of [
    [unscanned, false, at('02:17'), 1000, 'audit'], [passing, true, at('02:17'), 1000, 'audit'],
    [passing, false, at('00:17'), 1000, 'window'], [passing, false, at('23:50'), 1000, 'window'],
    [passing, false, at('02:17'), 481000, 'window'], [passing, false, at('02:17'), 1000, 'evidence'],
  ]) {
    const root = mkdtempSync(join(tmpdir(), 'capture-'));
    mkdirSync(join(root, 'run/handoff'), { recursive: true });
    const lines = [], log = console.log;
    console.log = line => lines.push(line);
    try {
      await prepare(sdk, { RUN_ROOT: root, CAPTURE_MODE: 'synthetic', CAPTURE_PERMIT: JSON.stringify(pins.permit) }, now, () => elapsed)
        .finish(report, failed, {});
    } finally { console.log = log; }
    assert.deepEqual(lines, ['boxp-1285 capture=skipped stage=' + stage]);
    assert.deepEqual(readdirSync(join(root, 'run/handoff')), ['done']);
    assert.equal(readFileSync(join(root, 'run/handoff/done'), 'utf8'), 'skipped');
    rmSync(root, { recursive: true });
  }
});

test('Drive inspection only reads metadata and refuses a shared root or a tight quota', async () => {
  const run = async (root, quota) => {
    const calls = [];
    const reply = body => ({ status: body ? 200 : 404, headers: {}, body: Buffer.from(JSON.stringify(body ?? {})) });
    await inspectDrive(async ({ method, url }) => {
      calls.push(method + ' ' + new URL(url).pathname);
      return reply(url.includes('/root') ? root : { storageQuota: quota });
    });
    return calls;
  };
  const folder = { mimeType: 'application/vnd.google-apps.folder', shared: false, trashed: false };
  const quota = { limit: '5500000000000', usage: '1000000000000' };
  assert.deepEqual(await run(folder, quota), ['GET /drive/v3/files/root', 'GET /drive/v3/about']);
  // The drive.file scope may hide the root. The created file is still checked.
  assert.deepEqual(await run(null, quota), ['GET /drive/v3/files/root', 'GET /drive/v3/about']);
  await assert.rejects(run({ ...folder, shared: true }, quota));
  await assert.rejects(run(folder, { ...quota, usage: '1790000000000' }));
  await assert.rejects(run(folder, { limit: quota.limit }));
});

test('the rehearsal launch leaves time for the pin to arrive from the other Application', () => {
  const { spec } = manifests('capture', 'synthetic', { pins }).langfuse.find(o => o.kind === 'Job');
  const settle = spec.template.spec.initContainers.at(-1);
  // Argo CD polls within 4 minutes and kubelet refreshes a projection within about 2 more.
  assert.deepEqual(settle.command, ['node', '-e', 'setTimeout(() => {}, 600000)']);
  assert.equal(settle.volumeMounts, undefined);
  // The main containers keep their own 900 s budget after the wait.
  assert.equal(spec.activeDeadlineSeconds, 1500);
  assert.equal(spec.backoffLimit, 0);
});

test('withdrawal leaves nothing, and only the last phase does', () => {
  for (const mode of ['synthetic', 'service']) assert.deepEqual(manifests('withdrawn', mode), { [admin]: [], langfuse: [] });
});

test('during the long observation only the closed restore Pod remains', () => {
  const plan = manifests('restore', 'service');
  assert.deepEqual(plan.langfuse, []);
  assert.deepEqual(plan[admin].map(o => [o.kind, o.metadata.name]), [['NetworkPolicy', 'boxp-1285-restore'],
    ['ConfigMap', 'boxp-1285-code'], ['ConfigMap', 'boxp-1285-public-peers'], ['Pod', 'boxp-1285-restore']]);
  const { ingress, egress } = plan[admin][0].spec;
  assert.deepEqual([ingress, egress], [[{ action: 'Deny' }], [{ action: 'Deny' }]]);
  // The running Pod and what it mounts must not be replaced by the withdrawal of the rest.
  const before = manifests('capture', 'service', { drive, pins })[admin];
  for (const o of plan[admin].slice(1)) assert.deepEqual(o, before.find(b => b.kind === o.kind && b.metadata.name === o.metadata.name));
});

test('the service capture only adds to the hourly audit', () => {
  const { metadata, spec } = retentionPatch(pins);
  assert.deepEqual(metadata, { name: 'langfuse-retention' });
  assert.deepEqual(Object.keys(spec), ['jobTemplate']);
  const { template } = spec.jobTemplate.spec;
  assert.deepEqual(Object.keys(spec.jobTemplate.spec), ['template']);
  assert.deepEqual(template.metadata.labels, { app: 'boxp-1285-capture' });
  const [main, api] = template.spec.containers;
  assert.deepEqual([main.name, api.name, template.spec.containers.length], ['retention', 'api', 2]);
  assert.equal(main.command, undefined);
  assert.match(main.image, /^docker\.io\/langfuse\/langfuse-worker:4\.99\.0@sha256:[0-9a-f]{64}$/);
  assert.ok(main.env.some(e => e.name === 'CAPTURE_MODE' && e.value === 'service'));
  assert.doesNotMatch(JSON.stringify(template), /secretKeyRef|"secret"/);
  // The API container never sees the audit's secrets, and the audit never sees the token.
  assert.ok(!main.volumeMounts.some(m => m.name === 'api'));
  // No separate launch exists: the audit itself is the only capture.
  assert.ok(!flat(manifests('capture', 'service', { drive, pins })).some(o => ['Job', 'CronJob'].includes(o.kind)));
});

// BOXP-1285: the code maps are immutable. A capture-side change must ship under a
// new name (only the hourly launch reads it), while the management side keeps its
// name so the waiting Pods are never replaced.
test('the capture-side code map is named by its content; the management side is not', async () => {
  const { createHash } = await import('node:crypto');
  const plan = manifests('prepare', 'service', { drive });
  const [capture] = plan.langfuse.filter(o => o.kind === 'ConfigMap' && o.metadata.name.startsWith('boxp-1285-code'));
  const hash = createHash('sha256').update(JSON.stringify(Object.entries(capture.data).sort())).digest('hex').slice(0, 10);
  assert.equal(capture.metadata.name, 'boxp-1285-code-' + hash);
  assert.equal(capture.immutable, true);
  assert.ok(plan[admin].some(o => o.kind === 'ConfigMap' && o.metadata.name === 'boxp-1285-code'));
  const volume = retentionPatch(pins).spec.jobTemplate.spec.template.spec.volumes.find(v => v.name === 'code');
  assert.equal(volume.configMap.name, capture.metadata.name);
});
