// Offline rehearsal. The API process never receives a role's private key.
import { awaitListener, roleLink } from './langfuse-channel.mjs';
import { isIPv4 } from 'node:net';
import { identity } from '../../argoproj/langfuse/files/langfuse-identity.mjs';
import { publicLine } from '../../argoproj/langfuse/files/langfuse-pod.mjs';
import { managementMs } from '../../argoproj/langfuse/files/langfuse-limits.mjs';
import { mountedRoutes, routedPeers } from './langfuse-peers.mjs';

const mountPath = '/run/boxp-1285';
const fields = { POD_NAME: 'metadata.name', POD_NAMESPACE: 'metadata.namespace',
  POD_IP: 'status.podIP', POD_UID: 'metadata.uid' };
function namespace(role) {
  if (role === 'capture') return 'langfuse';
  if (['manager','transfer','store','restore'].includes(role)) return 'codex-drive-backup';
  throw Error('invalid role');
}

export function roleInputs(role) {
  namespace(role);
  return {
    env: Object.entries(fields).map(([name, fieldPath]) => ({
      name, valueFrom: { fieldRef: { apiVersion: 'v1', fieldPath } },
    })),
    volumeMounts: [{ name: role === 'capture' ? 'permit' : 'peers', mountPath, readOnly: true }],
  };
}

export async function runRole({ role, env, deadline, publish, run, directory = mountPath }) {
  const { POD_NAME: name, POD_NAMESPACE: ns, POD_IP: ip, POD_UID: uid } = env;
  const capture = role === 'capture';
  const validName = capture ? /^langfuse-retention-[0-9]{8}-[a-z0-9]{5}$/.test(name)
    : name === 'boxp-1285-' + role;
  if (namespace(role) !== ns || !validName ||
      !isIPv4(ip) || !ip.startsWith('192.178.') ||
      !Number.isFinite(deadline) || deadline <= performance.now() ||
      deadline >= (capture ? 900000 : managementMs)) throw Error('invalid role inputs');
  const local = identity(role);
  try {
    await publish(publicLine(role, uid, local.cert));
    const routes = capture
      ? await routedPeers(directory + '/capture-local', deadline, role, uid, local, ip)
      : await mountedRoutes(directory, deadline, role, uid, local, ip);
    await run(routes);
  } finally { local.dispose(); }
}

// Bind the upstream listener only after all of its dependencies authenticate.
export async function awaitDownstream(role, { ips, peer }, deadline) {
  namespace(role);
  const targets = { capture: ['manager'], manager: ['transfer','restore'],
    transfer: ['store'], store: [], restore: [] };
  for (const target of targets[role]) {
    const link = roleLink(role, target, ips);
    await awaitListener({ ...peer(target), link, maxRequest: 0, maxResponse: 0,
      timeoutMs: 300000 }, deadline);
  }
}
