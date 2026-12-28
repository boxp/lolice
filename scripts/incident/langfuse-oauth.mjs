import { pinnedRoutes } from './langfuse-routes.mjs';
import { driveRequestMs } from '../../argoproj/langfuse/files/langfuse-limits.mjs';
import https from 'node:https';

// Only an integer HTTP status may travel with the failure (BOXP-1347).
const failure = status => Object.assign(Error('Drive request failed'), Number.isInteger(status) ? { status } : {});
const drive = 'https://www.googleapis.com';
const tokenURL = 'https://oauth2.googleapis.com/token';

// No redirect handler, connection pool, proxy or retry. The synthetic CA and
// loopback port are supplied together only by tests using dummy credentials.
function send({ method, url, headers = {}, body = Buffer.alloc(0), maxBytes = 65536 }, fixture, pins) {
  const target = new URL(url);
  return new Promise((resolve, reject) => {
    const req = https.request({
      hostname: fixture ? '127.0.0.1' : pins.get(target.hostname),
      port: fixture ? fixture.port : 443,
      servername: fixture ? 'localhost' : target.hostname,
      ca: fixture?.ca, rejectUnauthorized: true, agent: false, autoSelectFamily: false,
      method, path: target.pathname + target.search,
      headers: { ...headers, host: target.hostname, 'content-length': String(body.length) },
    });
    const timer = setTimeout(fail, driveRequestMs);
    function fail(status) {
      clearTimeout(timer);
      req.destroy();
      reject(failure(status));
    }
    req.on('error', () => fail());
    req.on('response', res => {
      res.on('error', () => fail(res.statusCode));
      res.on('aborted', () => fail(res.statusCode));
      // 404 only for one file's metadata (an unreadable root, or a deleted rehearsal
      // file); 204 only for DELETE of one file (BOXP-1347). Callers check the rest.
      const file = target.origin === drive && /^\/drive\/v3\/files\/[A-Za-z0-9_-]+$/.test(target.pathname) &&
        !target.searchParams.has('alt');
      const allowed = res.statusCode === 201 ? method === 'PUT' : res.statusCode === 404 ? method === 'GET' && file :
        res.statusCode === 204 ? method === 'DELETE' && file : [200, 206, 308].includes(res.statusCode);
      if (!allowed ||
          (res.statusCode === 308 && (method !== 'PUT' || res.headers.location))) return fail(res.statusCode);
      let size = 0;
      const chunks = [];
      res.on('data', chunk => {
        size += chunk.length;
        if (size > maxBytes) return fail(res.statusCode);
        chunks.push(chunk);
      });
      res.on('end', () => {
        clearTimeout(timer);
        if (!res.complete) return fail(res.statusCode);
        resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks) });
      });
    });
    req.end(body);
  });
}

export async function authorize({ client_id, client_secret, token }, fixture, addresses) {
  try {
    if (fixture && addresses !== undefined) throw failure();
    // Snapshot only validated literals. Preserve SNI and Host without DNS fallback.
    const pins = fixture ? null : new Map(pinnedRoutes(addresses).hostAliases.flatMap(
      ({ ip, hostnames }) => hostnames.map(name => [name, ip])));
    const refresh_token = JSON.parse(token).refresh_token;
    if (![client_id, client_secret, refresh_token].every(v =>
      typeof v === 'string' && /^[\x21-\x7e]+$/.test(v))) throw failure();
    const body = Buffer.from(new URLSearchParams({
      client_id, client_secret, refresh_token, grant_type: 'refresh_token',
    }).toString());
    const r = await send({ method: 'POST', url: tokenURL, body,
      headers: { 'content-type': 'application/x-www-form-urlencoded' } }, fixture, pins);
    const value = JSON.parse(r.body);
    if (r.status !== 200 || value.scope !== drive + '/auth/drive.file' ||
        value.token_type !== 'Bearer' || typeof value.access_token !== 'string' ||
        !/^[A-Za-z0-9._~+/-]+=*$/.test(value.access_token) ||
        !Number.isSafeInteger(value.expires_in) || value.expires_in <= 0) throw failure();
    return async request => {
      try {
        const target = new URL(request.url);
        if (target.origin !== drive || target.username || target.password || target.hash) throw failure();
        return await send({ ...request, headers: { ...request.headers,
          authorization: 'Bearer ' + value.access_token } }, fixture, pins);
      } catch (error) { throw failure(error?.status); }
    };
  } catch (error) { throw failure(error?.status); }
}
