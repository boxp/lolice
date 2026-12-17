import test from 'node:test';
import assert from 'node:assert/strict';
import { policies, oauthProjection, pinnedRoutes } from '../../../scripts/incident/langfuse-routes.mjs';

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


test('fixed hosts produce store-only /32 egress and Pod host aliases without mutation', () => {
  const before = structuredClone(policies);
  const pins = { 'oauth2.googleapis.com': '142.250.1.1', 'www.googleapis.com': '142.250.1.2' };
  const result = pinnedRoutes(pins);
  assert.deepEqual(policies, before);
  assert.deepEqual(result.hostAliases, [
    { ip: '142.250.1.1', hostnames: ['oauth2.googleapis.com'] },
    { ip: '142.250.1.2', hostnames: ['www.googleapis.com'] },
  ]);
  assert.deepEqual(result.policies.slice(0, 4), before.slice(0, 4));
  const expected = structuredClone(before[4]);
  expected.spec.egress.splice(-1, 0, { action: 'Allow', protocol: 'TCP', destination: {
    nets: ['142.250.1.1/32', '142.250.1.2/32'], ports: [443],
  } });
  assert.deepEqual(result.policies[4], expected);
  result.policies[0].spec.egress.length = 0;
  assert.deepEqual(policies, before);
  const same = pinnedRoutes({ ...pins, 'www.googleapis.com': pins['oauth2.googleapis.com'] });
  assert.deepEqual(same.policies[4].spec.egress.at(-2).destination.nets, ['142.250.1.1/32']);
  assert.deepEqual(same.hostAliases, [{ ip: '142.250.1.1', hostnames: ['oauth2.googleapis.com', 'www.googleapis.com'] }]);
});

test('rejects missing or extra hosts and non-public or malformed addresses', () => {
  const good = { 'oauth2.googleapis.com': '142.250.1.1', 'www.googleapis.com': '142.250.1.2' };
  for (const input of [null, {}, { 'oauth2.googleapis.com': '142.250.1.1' },
    { ...good, 'other.googleapis.com': '142.250.1.3' }]) assert.throws(() => pinnedRoutes(input));
  for (const ip of ['10.96.0.1', '192.168.10.102', '192.178.1.1', '127.0.0.1', '169.254.1.1',
    '172.16.0.1', '100.64.0.1', '192.0.2.1', '198.51.100.1', '203.0.113.1', '224.0.0.1',
    '240.0.0.1', '0.0.0.0', '142.250.1.1/32', '142.250.01.1', '::1', 123]) {
    assert.throws(() => pinnedRoutes({ ...good, 'www.googleapis.com': ip }), String(ip));
  }
});
