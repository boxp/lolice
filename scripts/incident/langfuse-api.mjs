import https from 'node:https';

const paths = {
  capture: '/api/v1/namespaces/langfuse/configmaps/langfuse-events-boxp-1285',
  store: '/api/v1/namespaces/codex-drive-backup/configmaps/langfuse-store-boxp-1285',
};
const failure = () => Error('API patch failed');

// One instance represents one attempt. The caller supplies the cluster Service IP,
// CA and short-lived token; only the local TLS fixture may select another port.
export function createPatch(options = {}) {
  const { role = 'capture' } = options;
  if (typeof role !== 'string' || !Object.hasOwn(paths, role)) throw failure();
  return transport(options, paths[role], 'PATCH');
}

const peers = '/api/v1/namespaces/codex-drive-backup/configmaps/boxp-1285-public-peers';
export const createPublisher = options => transport(options, peers, 'PATCH');
export const createPublicReader = options => transport(options, peers, 'GET');

function transport({ serviceIP, ca, token, timeoutMs = 10000, testOnly = false, port }, path, method) {
  if ((testOnly ? serviceIP !== '127.0.0.1' :
      serviceIP !== '10.96.0.1' || port !== undefined) ||
      (testOnly && (!Number.isInteger(port) || port < 1 || port > 65535)) ||
      !(typeof ca === 'string' || Buffer.isBuffer(ca)) || !ca.length ||
      typeof token !== 'string' || !token.length || /[\r\n]/.test(token) ||
      !Number.isInteger(timeoutMs) || timeoutMs < 1) throw failure();
  let used = false;
  return async input => {
    if (used) throw failure();
    used = method === 'PATCH';
    try {
      if (input?.method !== method || input.path !== path) throw failure();
      let body, limit = timeoutMs;
      const headers = { authorization: `Bearer ${token}`, accept: 'application/json' };
      if (method === 'PATCH') {
        if (input.contentType !== 'application/json-patch+json' || !Array.isArray(input.body)) throw failure();
        body = JSON.stringify(input.body);
        headers['content-type'] = input.contentType;
        headers['content-length'] = Buffer.byteLength(body);
      }
      if (method === 'GET' || input.remaining !== undefined) {
        if (!Number.isFinite(input.remaining) || input.remaining < 1) throw failure();
        limit = Math.min(limit, input.remaining);
      }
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
          method, agent: false, path, headers }, res => {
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
        timer = setTimeout(() => finish(true), limit);
        req.end(body);
      });
    } catch { throw failure(); }
  };
}

export function createPodReader(options) {
  const readers = new Map(['manager','transfer','store','restore'].map(role => {
    const path = '/api/v1/namespaces/codex-drive-backup/pods/boxp-1285-' + role;
    return [path, transport(options, path, 'GET')];
  }));
  return async input => {
    const read = readers.get(input?.path);
    if (!read) throw failure();
    return read(input);
  };
}
