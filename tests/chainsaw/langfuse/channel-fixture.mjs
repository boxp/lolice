import { execFileSync } from 'node:child_process';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

// All files belong to the caller's disposable directory. Never use real identities.
export function identities(dir, names) {
  const run = args => execFileSync('openssl', args, { stdio: 'ignore' });
  const path = name => join(dir, name);
  run(['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-keyout', path('ca.key'), '-out', path('ca.pem'), '-days', '1', '-subj', '/CN=synthetic CA', '-addext', 'basicConstraints=critical,CA:TRUE']);
  writeFileSync(path('leaf.ext'), 'basicConstraints=critical,CA:FALSE\nsubjectAltName=DNS:localhost\nextendedKeyUsage=serverAuth,clientAuth\n');
  const result = {};
  for (const [index, name] of names.entries()) {
    const key = path(`leaf-${index}.key`), csr = path(`leaf-${index}.csr`), cert = path(`leaf-${index}.pem`);
    run(['req', '-new', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-keyout', key, '-out', csr, '-subj', '/CN=localhost']);
    run(['x509', '-req', '-in', csr, '-CA', path('ca.pem'), '-CAkey', path('ca.key'), '-set_serial', String(index + 1), '-days', '1', '-extfile', path('leaf.ext'), '-out', cert]);
    Object.defineProperty(result, name, { value: { ca: readFileSync(path('ca.pem')), cert: readFileSync(cert), key: readFileSync(key) }, enumerable: true });
  }
  return result;
}
