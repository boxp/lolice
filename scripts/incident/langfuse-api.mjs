import https from 'node:https';

const paths = {
  capture: '/api/v1/namespaces/langfuse/configmaps/langfuse-events-boxp-1285',
  store: '/api/v1/namespaces/codex-drive-backup/configmaps/langfuse-store-boxp-1285',
};
const failure = () => Error('API patch failed');

// One instance represents one attempt. The caller supplies the cluster Service IP,
// CA and short-lived token; only the local TLS fixture may select another port.
export function createPatch({ serviceIP, ca, token, timeoutMs = 10000, testOnly = false, port, role = 'capture' } = {}) {
  if (typeof role !== 'string' || !Object.hasOwn(paths, role)) throw failure();
  const path = paths[role];
  if ((testOnly ? serviceIP !== '127.0.0.1' :
      serviceIP !== '10.96.0.1' || port !== undefined) ||
      (testOnly && (!Number.isInteger(port) || port < 1 || port > 65535)) ||
      !(typeof ca === 'string' || Buffer.isBuffer(ca)) || !ca.length ||
      typeof token !== 'string' || !token.length || /[\r\n]/.test(token) ||
      !Number.isInteger(timeoutMs) || timeoutMs < 1) throw failure();
  let used = false;
  return async input => {
    if (used) throw failure();
    used = true;
    try {
      if (input?.method !== 'PATCH' || input.path !== path ||
          input.contentType !== 'application/json-patch+json' || !Array.isArray(input.body)) throw failure();
      const body = JSON.stringify(input.body);
      return await new Promise((resolve, reject) => {
        let settled = false;
        let timer;
        const finish = (error, value) => {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          if (error) { req.destroy(); reject(failure()); } else resolve(value);
        };
        const req = https.request({ hostname: serviceIP, port: testOnly ? port : 443,
          servername: 'kubernetes.default.svc', ca, rejectUnauthorized: true,
          method: 'PATCH', path, agent: false,
          headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json-patch+json', 'content-length': Buffer.byteLength(body), accept: 'application/json' } }, res => {
          if (res.statusCode !== 200 || !/^application\/json(?:\s*;|\s*$)/i.test(res.headers['content-type'] ?? '')) return finish(true);
          const chunks = [];
          let size = 0;
          res.on('data', chunk => {
            size += chunk.length;
            if (size > 65536) return finish(true);
            chunks.push(chunk);
          });
          res.on('error', () => finish(true));
          res.on('aborted', () => finish(true));
          res.on('end', () => {
            try { finish(false, { status: res.statusCode, body: JSON.parse(Buffer.concat(chunks).toString('utf8')) }); }
            catch { finish(true); }
          });
        });
        req.on('error', () => finish(true));
        timer = setTimeout(() => finish(true), timeoutMs);
        req.end(body);
      });
    } catch { throw failure(); }
  };
}
