// Review fixture only. No application, binding or external transfer permission.
const admin = 'codex-drive-backup';
const capture = ['langfuse', 'boxp-1285-capture'];
const manager = [admin, 'boxp-1285-manager'];
const restore = [admin, 'boxp-1285-restore'];
const store = [admin, 'boxp-1285-store'];
const transfer = [admin, 'boxp-1285-transfer'];

const peer = ([ns, app]) => ({
  namespaceSelector: `kubernetes.io/metadata.name == '${ns}'`,
  selector: `app == '${app}'`,
});
const tcp = destination => ({ action: 'Allow', protocol: 'TCP', destination });
const from = (src, port) => ({ ...tcp({ ports: [port] }), source: peer(src) });
const to = (dst, port) => tcp({ ...peer(dst), ports: [port] });
function policy(subject, ingress, egress) {
  const [namespace, name] = subject;
  return {
    apiVersion: 'projectcalico.org/v3', kind: 'NetworkPolicy',
    metadata: { name, namespace },
    spec: {
      order: 10, selector: peer(subject).selector, types: ['Ingress', 'Egress'],
      ingress: [...ingress, { action: 'Deny' }],
      egress: [...egress, { action: 'Deny' }],
    },
  };
}

function apiRules() {
  return [
    tcp({ nets: ['10.96.0.1/32'], ports: [443] }),
    tcp({ nets: ['192.168.10.102/32', '192.168.10.103/32', '192.168.10.104/32'], ports: [6443] }),
  ];
}

export const policies = [
  policy(capture, [], [
    to(['langfuse', 'langfuse-minio'], 9000), to(manager, 8443),
    ...apiRules(),
  ]),
  policy(manager, [from(capture, 8443)], [to(transfer, 8444), to(restore, 8445)]),
  policy(restore, [from(manager, 8445)], []),
  policy(transfer, [from(manager, 8444)], [to(store, 8446)]),
  policy(store, [from(transfer, 8446)], apiRules()),
];

// Review fragment, not a Pod. Mount only on the dedicated receiving container.
export function oauthProjection(namespace, app) {
  if (namespace !== admin || app !== store[1]) throw Error('wrong role');
  const source = (name, keys) => ({ secret: { name, items: keys.map(key => ({ key, path: key })) } });
  return {
    volume: { name: 'drive-auth', projected: { defaultMode: 0o440, sources: [
      source('drive-backup-client', ['client_id', 'client_secret']),
      source('drive-backup-token', ['token']),
    ] } },
    mount: { name: 'drive-auth', mountPath: '/run/drive-auth', readOnly: true },
  };
}
