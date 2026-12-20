// Closed rehearsal only. The projection must be authenticated independently:
// a peer-controlled file cannot establish trust, even with valid certificates.
import { createHash, X509Certificate } from 'node:crypto';
import { isIPv4 } from 'node:net';
import { isDeepStrictEqual } from 'node:util';
import { open, readdir, readlink } from 'node:fs/promises';
import { setTimeout as sleep } from 'node:timers/promises';
import { bindPod, publicLine, podChannel } from '../../argoproj/langfuse/files/langfuse-pod.mjs';
import { managementMs } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

const roles = ['capture', 'manager', 'transfer', 'store', 'restore'];
const failure = () => Error('invalid public projection');

function records(lines) {
  if (lines.length !== roles.length) throw failure();
  const peers = new Map(), seen = new Set();
  for (const role of roles) {
    const line = lines[peers.size];
    const { uid, cert } = JSON.parse(line);
    if (seen.has(uid) || typeof cert !== 'string' ||
        publicLine(role, uid, Buffer.from(cert)) !== line) throw failure();
    seen.add(uid);
    peers.set(role, { role, uid, cert, fingerprint: new X509Certificate(cert).fingerprint256 });
  }
  return peers;
}

// Operator side. Only emit the canonical public fields, never the Pod objects.
export function packPublic(inputs) {
  try {
    const lines = inputs.map(input => {
      const { role, uid, cert } = bindPod(input);
      return publicLine(role, uid, Buffer.from(cert));
    });
    records(lines);
    return lines.join('\n');
  } catch { throw failure(); }
}

// Follow the volume's atomic symlink switch only between opens. Never combine
// reads from different revisions or fall back after a malformed publication.
async function snapshot(path) {
  const file = await open(path, 'r');
  try {
    const info = await file.stat();
    if (!info.isFile() || info.size > roles.length * 2049) throw failure();
    const data = Buffer.alloc(info.size + 1);
    const { bytesRead } = await file.read(data);
    if (bytesRead !== info.size) throw failure();
    return data.subarray(0, bytesRead).toString('utf8');
  } finally { await file.close(); }
}

export function projectedPeers(path, deadline, role, uid, local) {
  return awaitPeers(() => snapshot(path), deadline, role, uid, local);
}

async function awaitPeers(read, deadline, role, uid, local, mounted = false, route = null) {
  try {
    if (!Number.isFinite(deadline) || deadline >= (mounted ? managementMs : 900000)) throw failure();
    while (performance.now() < deadline) {
      const data = await read(deadline - performance.now());
      const readAt = performance.now();
      if (!data) {
        await sleep(Math.min(250, Math.max(0, deadline - performance.now())));
        continue;
      }
      const { peers, ips } = route ? parseRoutes(data) : { peers: records(data.split('\n')) };
      if (route && ips[role] !== route.ip) throw failure();
      const self = peers.get(role);
      const expires = mounted ? Math.min(deadline, readAt + 900000) : deadline;
      if (self.uid !== uid || self.cert !== local.cert.toString() || performance.now() >= expires)
        throw failure();
      const channel = peer => {
        if (!peers.has(peer) || performance.now() >= expires) throw failure();
        return podChannel(local, uid, self, peers.get(peer));
      };
      return route ? Object.freeze({ peer: channel, ips }) : channel;
    }
  } catch { throw failure(); }
  throw failure();
}

const name = 'boxp-1285-public-peers', namespace = 'codex-drive-backup';
const path = '/api/v1/namespaces/' + namespace + '/configmaps/' + name;
const initial = { ticket: 'BOXP-1285' };
function checkedPin({ uid, resourceVersion }) {
  if (typeof uid !== 'string' || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(uid) ||
      typeof resourceVersion !== 'string' || !resourceVersion.trim()) throw failure();
  return { uid, resourceVersion };
}

function extract(pin, { status, body }) {
  const meta = body.metadata;
  if (status !== 200 || body.apiVersion !== 'v1' || body.kind !== 'ConfigMap' ||
      meta.name !== name || meta.namespace !== namespace || meta.uid !== pin.uid ||
      meta.deletionTimestamp != null || body.binaryData != null ||
      typeof meta.resourceVersion !== 'string' || !meta.resourceVersion.trim()) throw failure();
  if (meta.resourceVersion === pin.resourceVersion && body.immutable === undefined &&
      isDeepStrictEqual(body.data, initial)) return '';
  const lines = body.data.public;
  if (meta.resourceVersion === pin.resourceVersion || body.immutable !== true ||
      typeof lines !== 'string' || !lines || Buffer.byteLength(lines) > 10245 ||
      !isDeepStrictEqual(body.data, { ...initial, public: lines })) throw failure();
  return lines;
}

// Only the independently verified publisher may write the dedicated object.
export async function publication(metadata, inputs, patch) {
  return writePublic(metadata, packPublic(inputs), patch);
}

async function writePublic(metadata, lines, patch, deadline = 899999) {
  try {
    const pin = checkedPin(metadata);
    const remaining = deadline - performance.now();
    if (remaining < 1) throw failure();
    const result = await patch({ remaining, method: 'PATCH', path, contentType: 'application/json-patch+json',
      body: [
        { op: 'test', path: '/metadata/uid', value: pin.uid },
        { op: 'test', path: '/metadata/resourceVersion', value: pin.resourceVersion },
        { op: 'test', path: '/data', value: { ...initial } },
        { op: 'add', path: '/data/public', value: lines },
        { op: 'add', path: '/immutable', value: true },
      ] });
    if (performance.now() >= deadline || extract(pin, result) !== lines) throw failure();
  } catch { throw failure(); }
}

export async function readCapture(metadata, get, deadline, uid, local) {
  const pin = checkedPin(metadata);
  return awaitPeers(async remaining => extract(pin, await get({ method: 'GET', path, remaining })),
    deadline, 'capture', uid, local);
}

// Kubernetes ConfigMap volume, mounted whole and read-only. Resolve once per
// poll. If kubelet has already removed that version, fail closed.
export async function mountedPeers(dir, deadline, role, uid, local) {
  return mounted(dir, deadline, role, uid, local, null);
}

export async function mountedRoutes(dir, deadline, role, uid, local, ip) {
  return mounted(dir, deadline, role, uid, local, { ip });
}

export async function routedPeers(file, deadline, role, uid, local, ip) {
  if (role !== 'capture') throw failure();
  return awaitPeers(async () => {
    try {
      const data = await snapshot(file);
      if (!data) throw failure();
      return data;
    } catch (error) {
      if (error.code === 'ENOENT') return '';
      throw error;
    }
  }, deadline, role, uid, local, false, { ip });
}

async function mounted(dir, deadline, role, uid, local, route) {
  if (!roles.includes(role) || role === 'capture') throw failure();
  return awaitPeers(async () => {
    const revision = await readlink(dir + '/..data');
    if (!/^\.\.[a-zA-Z0-9_.-]+$/.test(revision)) throw failure();
    const root = dir + '/' + revision;
    const names = (await readdir(root)).sort();
    if (await snapshot(root + '/ticket') !== initial.ticket) throw failure();
    if (isDeepStrictEqual(names, ['ticket'])) return '';
    if (!isDeepStrictEqual(names, ['public', 'ticket'])) throw failure();
    const lines = await snapshot(root + '/public');
    if (!lines) throw failure();
    return lines;
  }, deadline, role, uid, local, true, route);
}

const hashLines = lines => createHash('sha256').update(lines.join('\n')).digest('hex');

// Only the cluster Pod range is valid for addressed publications. Loopback
// fixtures continue to use the separate certificate-only rehearsal functions.
function checkedIP(ip) {
  if (!isIPv4(ip) || !ip.startsWith('192.178.')) throw failure();
  return ip;
}

function podIP({ spec, status }) {
  if (spec.hostNetwork || !Array.isArray(status.podIPs) || status.podIPs.length !== 1 ||
      status.podIPs[0].ip !== status.podIP) throw failure();
  return checkedIP(status.podIP);
}

const routeLine = (line, ip) => JSON.stringify({ line, ip: checkedIP(ip) });

function parseRoutes(data) {
  const ips = {};
  const lines = data.split('\n').map((row, i) => {
    const { line, ip } = JSON.parse(row);
    if (typeof line !== 'string' || row !== routeLine(line, ip)) throw failure();
    ips[roles[i]] = ip;
    return line;
  });
  if (new Set(Object.values(ips)).size !== roles.length) throw failure();
  return { peers: records(lines), ips: Object.freeze(ips) };
}

// Offline, after the operator has independently reviewed the four Pod specs.
export const managementDigest = inputs => reviewedDigest(inputs, false);
export const managementRouteDigest = inputs => reviewedDigest(inputs, true);

function reviewedDigest(inputs, routed) {
  try {
    if (inputs.length !== 4) throw failure();
    const seen = new Set();
    return hashLines(inputs.map((input, i) => {
      const { role, uid, cert } = bindPod(input);
      if (role !== roles[i+1] || seen.has(uid) ||
          input.before.metadata.name !== 'boxp-1285-' + role) throw failure();
      seen.add(uid);
      const line = publicLine(role, uid, Buffer.from(cert));
      if (!routed) return line;
      const ip = podIP(input.before);
      if (ip !== podIP(input.after)) throw failure();
      return routeLine(line, ip);
    }));
  } catch { throw failure(); }
}

// Legacy rehearsal with all five lines supplied independently.
export async function publishChecked(options) {
  try {
    const { lines, localLine } = options;
    if (typeof lines !== 'string' || Buffer.byteLength(lines) > 10245) throw failure();
    const proposed = lines.split('\n');
    records(proposed);
    if (proposed[0] !== localLine) throw failure();
    return await publishPinned({ ...options, digest: hashLines(proposed.slice(1)) });
  } catch { throw failure(); }
}

// Only the capture line is local. The four remote lines come directly from
// fixed API paths and must match the previously reviewed digest.
export const publishPinned = options => publish(options, false);
export const publishRoutes = options => publish(options, true);

async function publish({ pin, uid, ip, localLine, digest, get, patch, deadline }, routed) {
  try {
    if (!Number.isFinite(deadline) || deadline >= 900000 ||
        typeof localLine !== 'string' || Buffer.byteLength(localLine) > 2048 ||
        typeof digest !== 'string' || !/^[a-f0-9]{64}$/.test(digest)) throw failure();
    const proposed = [routed ? routeLine(localLine, ip) : localLine];
    for (const role of roles.slice(1)) {
      const remaining = deadline - performance.now();
      if (remaining < 1) throw failure();
      const name = 'boxp-1285-' + role;
      const { status, body } = await get({ method: 'GET', remaining,
        path: '/api/v1/namespaces/' + namespace + '/pods/' + name });
      const meta = body.metadata;
      if (status !== 200 || body.apiVersion !== 'v1' || body.kind !== 'Pod' ||
          meta.namespace !== namespace || meta.name !== name || meta.deletionTimestamp != null ||
          body.status.phase !== 'Running') throw failure();
      const container = id => {
        const matches = body.status.containerStatuses.filter(c => c.name === id);
        if (matches.length !== 1 || matches[0].restartCount !== 0 ||
            !/^(?:cri-o|containerd):\/\/[a-f0-9]{64}$/.test(matches[0].containerID)) throw failure();
        return matches[0].state;
      };
      const end = container('boxp-1285-public').terminated;
      if (!container(role).running || end?.exitCode !== 0 || end.reason !== 'Completed' ||
          typeof end.message !== 'string' || Buffer.byteLength(end.message) > 2048 ||
          JSON.parse(end.message).uid !== meta.uid) throw failure();
      proposed.push(routed ? routeLine(end.message, podIP(body)) : end.message);
    }
    const data = proposed.join('\n');
    const peers = routed ? parseRoutes(data).peers : records(proposed);
    if (peers.get('capture').uid !== uid ||
        hashLines(proposed.slice(1)) !== digest) throw failure();
    await writePublic(pin, data, patch, deadline);
    return data;
  } catch { throw failure(); }
}
