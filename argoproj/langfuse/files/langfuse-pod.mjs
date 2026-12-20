// Offline verifier. The caller obtains the reviewed Pod from the API before
// and after checking the public line in Loki. Never use Loki as the trust anchor.
import { X509Certificate } from 'node:crypto';
import { maxObjects } from './langfuse-limits.mjs';

const failure = () => Error('pod binding failed');
const uuid = value => typeof value === 'string' && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(value);
const roles = ['capture', 'manager', 'transfer', 'store', 'restore'];

export function sameExecution(before, after, stream, container) {
  return [before, after].every(pod => {
    const { name, namespace, uid, deletionTimestamp } = pod.metadata;
    const node = pod.spec.nodeName;
    const statuses = pod.status.containerStatuses.filter(c => c.name === container);
    const c = statuses[0];
    const id = /^(?:cri-o|containerd):\/\/([a-f0-9]{64})$/.exec(c?.containerID)?.[1];
    return uuid(uid) && uid === before.metadata.uid && !deletionTimestamp && !!node &&
      statuses.length === 1 && !!id && c.restartCount === 0 &&
      node === stream.node && stream.pod === name && stream.namespace === namespace &&
      stream.container === container && stream.stream === 'stdout' &&
      stream.filename === '/var/log/containers/' + name + '_' + namespace + '_' + container + '-' + id + '.log';
  });
}

export function publicLine(role, uid, pem) {
  try {
    if (!roles.includes(role) || !uuid(uid) || !Buffer.isBuffer(pem) || pem.length > 4096) throw failure();
    const cert = new X509Certificate(pem);
    if (!pem.equals(Buffer.from(cert.toString())) || cert.ca || !cert.verify(cert.publicKey) ||
        cert.subject !== 'CN=' + role || cert.subjectAltName !== 'DNS:localhost, DNS:' + role + '.boxp-1285.invalid' ||
        cert.publicKey.asymmetricKeyDetails?.namedCurve !== 'prime256v1') throw failure();
    return JSON.stringify({ role, uid, cert: cert.toString() });
  } catch { throw failure(); }
}

export function bindPod({ role, before, after, stream, observed }) {
  try {
    const container = role === 'capture' ? 'retention' : role;
    if (before.metadata.namespace !== (role === 'capture' ? 'langfuse' : 'codex-drive-backup') ||
        !sameExecution(before, after, stream, container) ||
        ![before, after].every(p => p.status.phase === 'Running' &&
          p.status.containerStatuses.find(c => c.name === container).state.running) ||
        !Array.isArray(observed) || observed.length !== 1 || typeof observed[0] !== 'string' ||
        Buffer.byteLength(observed[0]) > 2048) throw failure();
    const publisher = pod => {
      const records = pod.status.containerStatuses.filter(c => c.name === 'boxp-1285-public');
      const c = records[0], end = c?.state.terminated;
      if (records.length !== 1 || c.restartCount !== 0 || end?.exitCode !== 0 ||
          end.reason !== 'Completed' || end.message !== observed[0] ||
          !/^(?:cri-o|containerd):\/\/[a-f0-9]{64}$/.test(c.containerID)) throw failure();
      return c.containerID;
    };
    if (publisher(before) !== publisher(after)) throw failure();
    const uid = before.metadata.uid;
    const { cert } = JSON.parse(observed[0]);
    if (typeof cert !== 'string' || publicLine(role, uid, Buffer.from(cert)) !== observed[0]) throw failure();
    return Object.freeze({ role, uid, cert, fingerprint: new X509Certificate(cert).fingerprint256 });
  } catch { throw failure(); }
}

// Both records must come from the trusted, fixed set, never from a peer.
export function podChannel(local, uid, self, peer) {
  if (uid !== self.uid || uid === peer.uid || local.cert.toString() !== self.cert) throw failure();
  return local.channel(peer.role, Buffer.from(peer.cert), peer.fingerprint);
}

const count = n => Number.isSafeInteger(n) && n >= 0;
export function auditPassed(report, failed) {
  const audit = report?.audit;
  const s3 = audit?.s3, scan = audit?.marker_objects_s3;
  return failed === false && report?.retention_days === 30 && report.raw_event_days === 1 &&
    !Object.keys(report).some(k => k.endsWith('_error')) && report.scan_limit_reached === false &&
    Array.isArray(report.lifecycle) && report.lifecycle.length === 1 && report.lifecycle[0] === 'events/:1d' &&
    s3?.truncated === false && count(s3.objects) && s3.objects > 0 && s3.objects <= maxObjects &&
    Number.isFinite(s3.oldest_age_hours) && s3.oldest_age_hours >= 0 &&
    scan?.unscanned === 0 && scan.scanned === s3.objects && count(scan.matches) &&
    scan.matches <= scan.scanned && count(audit.marker_rows_ch) && count(audit.control_rows_ch);
}
