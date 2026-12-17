import { test } from 'node:test';
import assert from 'node:assert/strict';
import childProcess from 'node:child_process';
import { syncBuiltinESMExports } from 'node:module';
import { X509Certificate } from 'node:crypto';

for (const name of ['spawn', 'spawnSync', 'exec', 'execSync', 'execFile', 'execFileSync', 'fork']) {
  childProcess[name] = () => { throw new Error('child processes disabled'); };
}
syncBuiltinESMExports();
const { identity } = await import('../../../argoproj/langfuse/files/langfuse-identity.mjs');

test('issues a fresh P-256 role certificate without child processes', t => {
  const a = identity('capture'), b = identity('capture');
  t.after(() => { a.dispose(); b.dispose(); });
  const cert = new X509Certificate(a.cert), other = new X509Certificate(b.cert);
  assert.equal(cert.publicKey.asymmetricKeyType, 'ec');
  assert.equal(cert.publicKey.asymmetricKeyDetails.namedCurve, 'prime256v1');
  assert.equal(cert.subject, 'CN=capture');
  assert.equal(cert.issuer, cert.subject);
  assert.equal(cert.subjectAltName, 'DNS:localhost, DNS:capture.boxp-1285.invalid');
  assert.equal(cert.ca, false);
  assert.deepEqual(new Set(cert.keyUsage), new Set(['1.3.6.1.5.5.7.3.1', '1.3.6.1.5.5.7.3.2']));
  assert.equal(cert.verify(cert.publicKey), true);
  assert.equal(Date.parse(cert.validTo) - Date.parse(cert.validFrom), 86400000);
  assert.notEqual(cert.publicKey.export({ type: 'spki', format: 'pem' }), other.publicKey.export({ type: 'spki', format: 'pem' }));
  assert.throws(() => identity('unknown'));
});

test('public-only issuance and bad pins never export the private key', async t => {
  const { generateKeyPairSync } = await import('node:crypto');
  const { privateKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const exported = t.mock.method(Object.getPrototypeOf(privateKey), 'export');
  const a = identity('capture'), b = identity('manager');
  t.after(() => { a.dispose(); b.dispose(); });
  assert.throws(() => a.channel('manager', b.cert, 'bad pin'));
  assert.equal(exported.mock.callCount(), 0);
});
