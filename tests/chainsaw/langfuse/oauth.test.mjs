import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:https';
import { once } from 'node:events';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { identities } from './channel-fixture.mjs';
import { authorize } from '../../../scripts/incident/langfuse-oauth.mjs';

const synthetic = { client_id: 'fixture', client_secret: 'private&+', token: '{"refresh_token":"refresh+"}' };
for (const fault of ['ok', 'missing', 'broad', 'redirect', 'lost', 'oversize', 'bad-json', 'drive-redirect', 'drive-lost']) {
  test('dedicated TLS transport: ' + fault, async () => {
    const dir = mkdtempSync(join(tmpdir(), 'oauth-'));
    const tls = identities(dir, ['google']).google;
    const calls = [];
    const server = createServer(tls, async (req, res) => {
      const parts = [];
      for await (const part of req) parts.push(part);
      const body = Buffer.concat(parts).toString();
      calls.push(req.method + ' ' + req.url);
      const oauth = req.url === '/token';
      const mode = oauth ? fault : fault.replace(/^drive-/, '');
      if (mode === 'redirect') return res.writeHead(307, { location: '/unexpected' }).end();
      if (mode === 'lost') return req.socket.destroy();
      if (!oauth) {
        assert.equal(req.headers.authorization, 'Bearer synthetic');
        return res.end('ok');
      }
      assert.equal(req.headers.authorization, undefined);
      assert.deepEqual(Object.fromEntries(new URLSearchParams(body)), {
        client_id: 'fixture', client_secret: 'private&+', refresh_token: 'refresh+', grant_type: 'refresh_token',
      });
      if (mode === 'oversize') return res.end('x'.repeat(65537));
      if (mode === 'bad-json') return res.end('private&+');
      res.end(JSON.stringify({ access_token: 'synthetic', token_type: 'Bearer', expires_in: 3600,
        scope: mode === 'missing' ? undefined : 'https://www.googleapis.com/auth/drive.file' + (mode === 'broad' ? ' other' : '') }));
    });
    try {
      server.listen(0, '127.0.0.1');
      await once(server, 'listening');
      const execute = async () => {
        const request = await authorize(synthetic, { port: server.address().port, ca: tls.ca });
        await assert.rejects(request({ method: 'GET', url: 'https://www.googleapis.com.example/drive/v3/about' }));
        await assert.rejects(request({ method: 'GET', url: 'https://oauth2.googleapis.com/token' }));
        const r = await request({ method: 'GET', url: 'https://www.googleapis.com/drive/v3/about' });
        assert.equal(r.body.toString(), 'ok');
      };
      if (fault === 'ok') await execute();
      else await assert.rejects(execute(), /^Error: Drive request failed$/);
      assert.deepEqual(calls, fault === 'ok' || fault.startsWith('drive-') ?
        ['POST /token', 'GET /drive/v3/about'] : ['POST /token']);
    } finally {
      server.closeAllConnections();
      server.close();
      rmSync(dir, { recursive: true, force: true });
    }
  });
}
