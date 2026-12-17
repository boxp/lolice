// Offline rehearsal. Only cert may leave the role. Channel options are private.
import { X509Certificate, generateKeyPairSync, randomBytes, sign } from 'node:crypto';

const pairs = [
  ['capture', 'manager'], ['manager', 'transfer'],
  ['manager', 'restore'], ['transfer', 'store'],
];
const san = role => 'DNS:localhost, DNS:' + role + '.boxp-1285.invalid';
const failure = () => new Error('invalid channel identity');

// DER encoders for the fixed certificate profile below, not a general ASN.1 API.
const der = (tag, ...parts) => {
  const body = Buffer.concat(parts);
  const length = body.length < 128 ? Buffer.of(body.length) :
    body.length < 256 ? Buffer.of(0x81, body.length) : Buffer.of(0x82, body.length >> 8, body.length & 255);
  return Buffer.concat([Buffer.of(tag), length, body]);
};
const seq = (...parts) => der(0x30, ...parts);
const oid = hex => der(0x06, Buffer.from(hex, 'hex'));
const algorithm = seq(oid('2a8648ce3d040302')); // ecdsa-with-SHA256
const utc = date => der(0x17, Buffer.from(date.toISOString().replace(/[-:T]/g, '').slice(2, 14) + 'Z'));
const extension = (id, value, critical = false) => seq(oid(id),
  ...(critical ? [der(0x01, Buffer.of(0xff))] : []), der(0x04, value));

export function identity(role) {
  if (!pairs.some(pair => pair.includes(role))) throw failure();
  let key;
  let disposed = false;
  try {
    let pair = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
    const name = seq(der(0x31, seq(oid('550403'), der(0x0c, Buffer.from(role)))));
    const now = new Date();
    const serial = randomBytes(16);
    serial[0] = (serial[0] & 0x7f) || 1;
    const extensions = der(0xa3, seq(
      extension('551d13', seq(), true), // basicConstraints: CA false
      extension('551d11', seq(der(0x82, Buffer.from('localhost')),
        der(0x82, Buffer.from(role + '.boxp-1285.invalid')))),
      extension('551d25', seq(oid('2b06010505070301'), oid('2b06010505070302'))),
    ));
    const tbs = seq(der(0xa0, der(0x02, Buffer.of(2))), der(0x02, serial), algorithm,
      name, seq(utc(now), utc(new Date(now.getTime() + 86400000))), name,
      pair.publicKey.export({ type: 'spki', format: 'der' }), extensions);
    const signature = sign('sha256', tbs, pair.privateKey);
    const certificate = seq(tbs, algorithm, der(0x03, Buffer.of(0), signature));
    const cert = Buffer.from('-----BEGIN CERTIFICATE-----\n' +
      certificate.toString('base64').match(/.{1,64}/g).join('\n') + '\n-----END CERTIFICATE-----\n');
    return {
      cert,
      dispose() { disposed = true; pair = undefined; key?.fill(0); },
      channel(peer, pem, fingerprint) {
        if (disposed || role === peer || !pairs.some(pair => pair.includes(role) && pair.includes(peer)) ||
            !Buffer.isBuffer(pem) || pem.length > 4096) throw failure();
        const ca = Buffer.from(pem);
        let remote;
        try { remote = new X509Certificate(ca); } catch { throw failure(); }
        if (!ca.equals(Buffer.from(remote.toString())) || remote.ca ||
            remote.subjectAltName !== san(peer) || remote.fingerprint256 !== fingerprint) throw failure();
        // Publishing the public record alone never requires a PEM private key.
        key ??= Buffer.from(pair.privateKey.export({ type: 'pkcs8', format: 'pem' }));
        pair = undefined;
        return { ca, cert, key, peerFingerprint: fingerprint };
      },
    };
  } catch {
    key?.fill(0);
    throw failure();
  }
}
