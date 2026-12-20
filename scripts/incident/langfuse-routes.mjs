// Review fixture only. No application, binding or external transfer permission.
import { BlockList, isIPv4 } from 'node:net';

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

// The addresses are supplied by the caller after independently verifying the DNS mapping.
export function pinnedRoutes(pins) {
  const hosts = ['oauth2.googleapis.com', 'www.googleapis.com'];
  if (!pins || typeof pins !== 'object' || Array.isArray(pins) ||
      Reflect.ownKeys(pins).length !== hosts.length ||
      !hosts.every(host => Object.hasOwn(pins, host))) throw Error('invalid pins');

  // Special-purpose, private, documentation, multicast and reserved IPv4 ranges.
  const excluded = [
    ['0.0.0.0', 8], ['10.0.0.0', 8], ['100.64.0.0', 10], ['127.0.0.0', 8],
    ['169.254.0.0', 16], ['172.16.0.0', 12], ['192.0.0.0', 24],
    ['192.0.2.0', 24], ['192.88.99.0', 24], ['192.168.0.0', 16],
    ['192.178.0.0', 16], ['198.18.0.0', 15], ['198.51.100.0', 24],
    ['203.0.113.0', 24], ['224.0.0.0', 4], ['240.0.0.0', 4],
  ];
  const blocked = new BlockList();
  for (const [base, bits] of excluded) blocked.addSubnet(base, bits);
  const aliases = new Map();
  for (const host of hosts) {
    const ip = pins[host];
    if (!isIPv4(ip) || blocked.check(ip)) throw Error('invalid IPv4');
    if (!aliases.has(ip)) aliases.set(ip, []);
    aliases.get(ip).push(host);
  }
  const result = structuredClone(policies);
  result.find(p => p.metadata.namespace === admin && p.metadata.name === store[1]).spec.egress
    .splice(-1, 0, tcp({ nets: [...aliases.keys()].map(ip => `${ip}/32`), ports: [443] }));
  return { policies: result, hostAliases: [...aliases].map(([ip, hostnames]) => ({ ip, hostnames })) };
}

// What the cluster run applies. The hourly audit keeps its own dependencies; the
// rehearsal's audit runs on loopback, so it gets no production destination.
export function runPolicies(mode, drive) {
  const result = mode === 'service' ? pinnedRoutes(drive).policies : structuredClone(policies);
  const { egress } = result.find(p => p.metadata.name === capture[1]).spec;
  if (mode !== 'service') {
    egress.splice(0, 1);
    return result;
  }
  const dns = protocol => ({ action: 'Allow', protocol, destination: {
    namespaceSelector: "kubernetes.io/metadata.name == 'kube-system'", selector: "k8s-app == 'kube-dns'", ports: [53] } });
  egress.unshift(dns('UDP'), dns('TCP'), to(['langfuse', 'langfuse-web'], 3000), to(['langfuse', 'langfuse-clickhouse'], 8123));
  return result;
}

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
