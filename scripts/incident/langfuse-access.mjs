// Offline review only. No sync target, API calls or credential generation.
import { policies } from './langfuse-routes.mjs';
export function temporaryAccess() {
  const admin = 'codex-drive-backup';
  const group = 'rbac.authorization.k8s.io';
  const apiVersion = group + '/v1';
  const account = (namespace, name) => ({ apiVersion: 'v1', kind: 'ServiceAccount',
    metadata: { namespace, name }, automountServiceAccountToken: false });
  const capture = account('langfuse', 'boxp-1285-capture');
  const store = account(admin, 'boxp-1285-store');
  const roles = [], bindings = [];
  function grant(subject, namespace, name, ...rules) {
    const metadata = { namespace, name };
    roles.push({ apiVersion, kind: 'Role', metadata, rules });
    bindings.push({ apiVersion, kind: 'RoleBinding', metadata,
      roleRef: { apiGroup: group, kind: 'Role', name },
      subjects: [{ kind: 'ServiceAccount', ...subject.metadata }] });
  }
  const patch = name => ({ apiGroups: [''], resources: ['configmaps'],
    resourceNames: [name], verbs: ['patch'] });
  grant(capture, 'langfuse', 'boxp-1285-capture', patch('langfuse-events-boxp-1285'));
  grant(capture, admin, 'boxp-1285-publish', patch('boxp-1285-public-peers'), {
    apiGroups: [''], resources: ['pods'], verbs: ['get'],
    resourceNames: ['manager','transfer','store','restore'].map(role => 'boxp-1285-' + role),
  });
  grant(store, admin, 'boxp-1285-store', patch('langfuse-store-boxp-1285'));
  return { accounts: [capture, store], roles, bindings };
}

// Offline cut-off manifest. Keep deny rules until every matching Pod is gone.
export function withdrawal() {
  const { accounts, roles } = temporaryAccess();
  const closed = structuredClone(policies);
  for (const { spec } of closed) {
    spec.ingress = [{ action: 'Deny' }];
    spec.egress = [{ action: 'Deny' }];
  }
  return { accounts, roles, bindings: [], policies: closed };
}
