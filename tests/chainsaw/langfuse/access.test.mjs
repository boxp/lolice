import test from 'node:test';
import assert from 'node:assert/strict';
import { temporaryAccess } from '../../../scripts/incident/langfuse-access.mjs';

test('only two principals and seven exact resource operations', () => {
  const { accounts, roles, bindings } = temporaryAccess();
  assert.deepEqual(accounts.map(sa => [sa.metadata.namespace, sa.metadata.name, sa.automountServiceAccountToken]), [
    ['langfuse','boxp-1285-capture',false], ['codex-drive-backup','boxp-1285-store',false],
  ]);
  assert.equal(roles.length, 3);
  assert.equal(bindings.length, 3);
  const grants = [];
  for (const binding of bindings) {
    assert.equal(binding.kind, 'RoleBinding');
    assert.equal(binding.roleRef.kind, 'Role');
    assert.equal(binding.subjects.length, 1);
    const [sa] = binding.subjects;
    assert.equal(sa.kind, 'ServiceAccount');
    assert.ok(accounts.some(a => a.metadata.name === sa.name && a.metadata.namespace === sa.namespace));
    const ns = binding.metadata.namespace;
    const role = roles.find(r => r.metadata.namespace === ns && r.metadata.name === binding.roleRef.name);
    assert.equal(role.kind, 'Role');
    for (const rule of role.rules) {
      assert.deepEqual(rule.apiGroups, ['']);
      assert.ok(rule.resourceNames.length);
      for (const verb of rule.verbs) for (const resource of rule.resources)
        for (const name of rule.resourceNames) grants.push([sa.name,ns,verb,resource,name].join('/'));
    }
  }
  assert.deepEqual(grants.sort(), [
    'boxp-1285-capture/langfuse/patch/configmaps/langfuse-events-boxp-1285',
    'boxp-1285-capture/codex-drive-backup/patch/configmaps/boxp-1285-public-peers',
    ...['manager','transfer','restore','store'].map(r => 'boxp-1285-capture/codex-drive-backup/get/pods/boxp-1285-'+r),
    'boxp-1285-store/codex-drive-backup/patch/configmaps/langfuse-store-boxp-1285',
  ].sort());
});

import { withdrawal } from '../../../scripts/incident/langfuse-access.mjs';
import { pinnedRoutes } from '../../../scripts/incident/langfuse-routes.mjs';

test('withdraw bindings and every allow while retaining all five deny policies', () => {
  const live = pinnedRoutes({ 'oauth2.googleapis.com': '142.250.1.1', 'www.googleapis.com': '142.250.1.2' });
  const { accounts, roles } = temporaryAccess();
  const expected = live.policies.map(({ spec, ...policy }) => ({
    ...policy, spec: { ...spec, ingress: [{ action: 'Deny' }], egress: [{ action: 'Deny' }] },
  }));
  assert.deepEqual(withdrawal(), { accounts, roles, bindings: [], policies: expected });
});
