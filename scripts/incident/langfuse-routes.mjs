// Review fixture only. No application, binding or external transfer permission.
const admin = 'codex-drive-backup';
const capture = ['langfuse', 'boxp-1285-capture'];
const manager = [admin, 'boxp-1285-manager'];
const restore = [admin, 'boxp-1285-restore'];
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

export const policies = [
  policy(capture, [], [
    to(['langfuse', 'langfuse-minio'], 9000), to(manager, 8443),
    tcp({ nets: ['10.96.0.1/32'], ports: [443] }),
    tcp({ nets: ['192.168.10.102/32', '192.168.10.103/32', '192.168.10.104/32'], ports: [6443] }),
  ]),
  policy(manager, [from(capture, 8443)], [to(transfer, 8444), to(restore, 8445)]),
  policy(restore, [from(manager, 8445)], []),
  policy(transfer, [from(manager, 8444)], [to(['drive-broker', 'drive-broker'], 8446)]),
];
