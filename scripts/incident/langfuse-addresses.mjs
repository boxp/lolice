import { bindPod } from '../../argoproj/langfuse/files/langfuse-pod.mjs';
import { roleLink } from './langfuse-channel.mjs';

// Offline verification of independently observed API and public-line evidence.
export function bindAddresses(evidence) {
  const ips = {}, records = {}, uids = new Set();
  if (!Array.isArray(evidence) || evidence.length !== 5) throw Error('expected five Pods');
  for (const entry of evidence) {
    const record = bindPod(entry);
    const { role, uid } = record;
    const ip = entry.before.status.podIP;
    if (Object.hasOwn(records, role) || uids.has(uid) ||
      ![entry.before, entry.after].every(({ spec, status }) =>
        !spec.hostNetwork && status.podIP === ip && Array.isArray(status.podIPs) &&
        status.podIPs.length === 1 && status.podIPs[0].ip === ip))
      throw Error('invalid Pod address binding');
    ips[role] = ip;
    records[role] = record;
    uids.add(uid);
  }
  roleLink('capture', 'manager', ips);
  return Object.freeze({ ips: Object.freeze(ips), records: Object.freeze(records) });
}
