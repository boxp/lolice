// Only run inside isolated-routes.sh. Require the synthetic local addresses before any request.
import { withdrawal } from '../../../scripts/incident/langfuse-access.mjs';
import assert from 'node:assert/strict';
import { readFileSync, readlinkSync, writeFileSync } from 'node:fs';
import { once } from 'node:events';
import { createServer } from 'node:https';
import { networkInterfaces } from 'node:os';
import { authorize } from '../../../scripts/incident/langfuse-oauth.mjs';
import { pinnedRoutes } from '../../../scripts/incident/langfuse-routes.mjs';

const pins = { 'oauth2.googleapis.com': '142.250.1.1', 'www.googleapis.com': '142.250.1.2' };
assert.ok(process.env.OUTER_NET && process.env.OUTER_NET !== readlinkSync("/proc/self/ns/net"));
assert.deepEqual(Object.keys(networkInterfaces()), ['lo']);
const credentials = { client_id: 'synthetic', client_secret: 'test', token: '{"refresh_token":"test"}' };
const calls = [], servers = [];
try {
  for (const [host, ip] of Object.entries(pins)) {
    const i = ip.at(-1);
    const server = createServer({ key: readFileSync(i + '.key'), cert: readFileSync(i + '.crt') }, (req, res) => {
      assert.equal(req.socket.servername, host);
      assert.equal(req.headers.host, host);
      calls.push(req.url);
      res.end(JSON.stringify({ access_token: 'synthetic', token_type: 'Bearer', expires_in: 600,
        scope: 'https://www.googleapis.com/auth/drive.file' }));
    });
    server.listen(443, ip);
    await once(server, 'listening');
    servers.push(server);
  }
  const request = await authorize(credentials, undefined, pins);
  await request({ method: 'GET', url: 'https://www.googleapis.com/drive/v3/about' });
  await assert.rejects(authorize(credentials, undefined, { ...pins, 'oauth2.googleapis.com': pins['www.googleapis.com'] }));
  await assert.rejects(authorize(credentials));
  assert.deepEqual(calls, ['/token', '/drive/v3/about']);
  console.log('TLS hosts matched, wrong identity and missing pins rejected');
  const { policies } = pinnedRoutes(pins);
  writeFileSync('policies.json', JSON.stringify(policies));
  writeFileSync('withdrawal.json', JSON.stringify(withdrawal().policies));
} finally {
  for (const server of servers) server.close();
}
