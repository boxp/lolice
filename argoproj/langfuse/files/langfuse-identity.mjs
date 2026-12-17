// Offline rehearsal. Only cert may leave the role. Channel options are private.
import { X509Certificate } from 'node:crypto';
import { spawnSync } from 'node:child_process';

const pairs = [
  ['capture', 'manager'], ['manager', 'transfer'],
  ['manager', 'restore'], ['transfer', 'store'],
];
const san = role => 'DNS:localhost, DNS:' + role + '.boxp-1285.invalid';
const failure = () => new Error('invalid channel identity');

export function identity(role) {
  if (!pairs.some(pair => pair.includes(role))) throw failure();
  const options = { timeout: 5000, env: { PATH: '/usr/bin:/bin', OPENSSL_CONF: '/dev/null' } };
  const generated = spawnSync('openssl', [
    'genpkey', '-algorithm', 'EC', '-pkeyopt', 'ec_paramgen_curve:P-256',
  ], options);
  const key = generated.stdout;
  let disposed = false;
  try {
    if (generated.status !== 0 || !key?.length) throw failure();
    // Node uses a socket for child stdin. A pipe lets OpenSSL reopen /dev/stdin.
    const result = spawnSync('/bin/sh', [
      '-c', 'cat | openssl "$@"', 'issue',
      'req', '-new', '-x509', '-key', '/dev/stdin', '-days', '1',
      '-subj', '/CN=' + role, '-addext', 'basicConstraints=critical,CA:FALSE',
      '-addext', 'subjectAltName=' + san(role), '-addext', 'extendedKeyUsage=serverAuth,clientAuth',
    ], { ...options, input: key });
    if (result.status !== 0) throw failure();
    const cert = result.stdout;
    return {
      cert,
      dispose() { disposed = true; key.fill(0); },
      channel(peer, pem, fingerprint) {
        if (disposed || role === peer || !pairs.some(pair => pair.includes(role) && pair.includes(peer)) ||
            !Buffer.isBuffer(pem) || pem.length > 4096) throw failure();
        const ca = Buffer.from(pem);
        let remote;
        try { remote = new X509Certificate(ca); } catch { throw failure(); }
        if (!ca.equals(Buffer.from(remote.toString())) || remote.ca ||
            remote.subjectAltName !== san(peer) || remote.fingerprint256 !== fingerprint) throw failure();
        return { ca, cert, key, peerFingerprint: fingerprint };
      },
    };
  } catch {
    key?.fill(0);
    throw failure();
  }
}
