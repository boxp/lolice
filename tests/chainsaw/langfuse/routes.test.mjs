import test from 'node:test';
import assert from 'node:assert/strict';
import { policies, oauthProjection } from '../../../scripts/incident/langfuse-routes.mjs';

const source = 'langfuse';
const admin = 'codex-drive-backup';
const peers = [
  [source, 'boxp-1285-capture'], [admin, 'boxp-1285-manager'],
  [admin, 'boxp-1285-restore'], [admin, 'boxp-1285-transfer'],
  [admin, 'boxp-1285-store'], [source, 'langfuse-minio'],
];

test('ordered allow list with explicit denial before namespace defaults', () => {
  assert.equal(policies.length, 5);
  const ingress = [[], [[0, 8443]], [[1, 8445]], [[1, 8444]], [[3, 8446]]];
  const egress = [[[5, 9000], [1, 8443]], [[3, 8444], [2, 8445]], [], [[4, 8446]], []];
  for (const [index, { metadata, spec }] of policies.entries()) {
    const [ns, app] = peers[index];
    assert.equal(metadata.namespace, ns);
    assert.equal(spec.selector, `app == '${app}'`);
    assert.equal(spec.order, 10);
    assert.deepEqual(spec.types, ['Ingress', 'Egress']);
    for (const [dir, expected] of [['ingress', ingress[index]], ['egress', egress[index]]]) {
      const rules = [...spec[dir]];
      assert.deepEqual(rules.pop(), { action: 'Deny' });
      if (dir === 'egress' && (index === 0 || index === 4)) {
        assert.deepEqual(rules.splice(-2), [
          { action: 'Allow', protocol: 'TCP', destination: { nets: ['10.96.0.1/32'], ports: [443] } },
          { action: 'Allow', protocol: 'TCP', destination: {
            nets: ['192.168.10.102/32', '192.168.10.103/32', '192.168.10.104/32'], ports: [6443] } },
        ]);
      }
      assert.equal(rules.length, expected.length);
      for (const [i, [peer, port]] of expected.entries()) {
        const [namespace, name] = peers[peer];
        const target = { namespaceSelector: `kubernetes.io/metadata.name == '${namespace}'`, selector: `app == '${name}'` };
        assert.deepEqual(rules[i], dir === 'ingress'
          ? { action: 'Allow', protocol: 'TCP', source: target, destination: { ports: [port] } }
          : { action: 'Allow', protocol: 'TCP', destination: { ...target, ports: [port] } });
      }
    }
  }
});

test('only the dedicated store has a read-only, key-specific projection', () => {
  for (const [ns, app] of peers) {
    if (app !== 'boxp-1285-store') assert.throws(() => oauthProjection(ns, app));
  }
  assert.throws(() => oauthProjection(source, 'boxp-1285-store'));
  const { volume, mount } = oauthProjection(admin, 'boxp-1285-store');
  assert.deepEqual(mount, { name: 'drive-auth', readOnly: true, mountPath: '/run/drive-auth' });
  assert.deepEqual(volume, { name: 'drive-auth', projected: { defaultMode: 0o440, sources: [
    { secret: { name: 'drive-backup-client', items: [
      { key: 'client_id', path: 'client_id' }, { key: 'client_secret', path: 'client_secret' },
    ] } },
    { secret: { name: 'drive-backup-token', items: [{ key: 'token', path: 'token' }] } },
  ] } });
});
