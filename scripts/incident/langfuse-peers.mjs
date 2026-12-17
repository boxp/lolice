// Closed rehearsal only. The projection must be authenticated independently:
// a peer-controlled file cannot establish trust, even with valid certificates.
import { X509Certificate } from 'node:crypto';
import { open } from 'node:fs/promises';
import { setTimeout as sleep } from 'node:timers/promises';
import { bindPod, publicLine, podChannel } from '../../argoproj/langfuse/files/langfuse-pod.mjs';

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

export async function projectedPeers(path, deadline, role, uid, local) {
  try {
    if (!Number.isFinite(deadline) || deadline >= 900000) throw failure();
    while (performance.now() < deadline) {
      const data = await snapshot(path);
      if (!data) {
        await sleep(Math.min(250, Math.max(0, deadline - performance.now())));
        continue;
      }
      const peers = records(data.split('\n'));
      const self = peers.get(role);
      if (self.uid !== uid || self.cert !== local.cert.toString() || performance.now() >= deadline)
        throw failure();
      return peer => {
        if (!peers.has(peer) || performance.now() >= deadline) throw failure();
        return podChannel(local, uid, self, peers.get(peer));
      };
    }
  } catch { throw failure(); }
  throw failure();
}
