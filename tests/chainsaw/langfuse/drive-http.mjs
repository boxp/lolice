import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { createServer } from 'node:http';
import { createServer as createTLS } from 'node:https';
import { once } from 'node:events';
import assert from 'node:assert/strict';
import { tmpdir } from 'node:os';

// Simulate only the Google end. Each bb runs in a fresh process without credentials.
export async function mockDrive(fault, tls) {
  const calls = [];
  const chunks = [];
  let created = 'BOXP-1285.bin', deleted = false;
  const children = new Set();
  const handler = async (req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const path = url.pathname;
    calls.push(req.method + ' ' + path);
    const parts = [];
    for await (const piece of req) parts.push(piece);
    const body = Buffer.concat(parts);
    const json = data => res.end(JSON.stringify(data));
    if (tls && path === '/token') {
      if (req.headers.authorization || new URLSearchParams(body.toString()).get('refresh_token') !== 'fixture')
        return res.writeHead(403).end();
      return json({ access_token: 'synthetic', token_type: 'Bearer', expires_in: 3600,
        scope: 'https://www.googleapis.com/auth/' + (fault === 'token-scope' ? 'drive' : 'drive.file') });
    }
    if (req.headers.authorization !== 'Bearer synthetic') return res.writeHead(403).end();
    if (path === '/unexpected') return res.writeHead(400).end();
    if (fault === 'quota-changed' && calls.length === 3) return json({ storageQuota: { limit: '9000000000' } });
    if (fault === 'redirect-' + req.method || fault === 'lost-' + req.method) {
      if (fault.startsWith('redirect-')) return res.writeHead(307, { Location: base + '/unexpected' }).end();
      if (calls.filter(c => c.startsWith(req.method + ' ')).length === 1) return req.socket.destroy();
      return res.writeHead(500).end();
    }
    // The drive.file scope may not read the root: Google answers 404.
    if (fault === 'unseen-root' && path.endsWith('/root') || fault === 'missing-about' && path.endsWith('/about'))
      return res.writeHead(404).end('{}');
    if (fault === 'denied-root' && path.endsWith('/root')) return res.writeHead(403).end('{}');
    if (path === '/drive/v3/files/root')
      return json({ mimeType: 'application/vnd.google-apps.folder', shared: false, trashed: false });
    if (path === '/drive/v3/about')
      return json({ storageQuota: { limit: tls ? '6000000000000' : '9000000000', usage: '1' } });
    if (tls && path === '/upload/drive/v3/files' && req.method === 'POST') {
      const { name } = JSON.parse(body);
      assert.ok(['BOXP-1285.bin', 'BOXP-1347-rehearsal.bin'].includes(name));
      assert.deepEqual(JSON.parse(body), { name, mimeType: 'application/octet-stream' });
      created = name;
      return res.writeHead(200, { Location: 'https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=x' }).end();
    }
    if (!tls && path === '/upload/drive/v3/files')
      return res.writeHead(200, { Location: base + '/session' }).end();
    if (path === '/session' || (tls && req.method === 'PUT' && url.searchParams.get('upload_id') === 'x')) {
      const start = chunks.reduce((n, c) => n + c.length, 0);
      const end = start + body.length - 1;
      const total = Number(req.headers['content-range'].split('/')[1]);
      if (req.headers['content-range'] !== `bytes ${start}-${end}/${total}`) return res.writeHead(400).end();
      chunks.push(body);
      if (end + 1 < total) return res.writeHead(308, { Range: 'bytes=0-' + end }).end();
      if (fault === 'unseen-root') res.statusCode = 201;
      return json({ id: 'fixture_1' });
    }
    if (path !== '/drive/v3/files/fixture_1' || deleted) return res.writeHead(404).end('{}');
    // BOXP-1347 rehearsal: only the created ID is deleted, then it is gone.
    if (req.method === 'DELETE') {
      if (fault === 'delete-denied') return res.writeHead(403).end('{}');
      deleted = true;
      return res.writeHead(204).end();
    }
    const bytes = Buffer.concat(chunks);
    if (url.searchParams.get('alt') !== 'media') {
      // Like Google Drive: MD5 always, SHA-256 possibly not yet for a just-created file.
      const meta = { id: 'fixture_1', name: created, size: String(bytes.length), shared: false,
        trashed: false, md5Checksum: createHash('md5').update(bytes).digest('hex'),
        sha256Checksum: createHash('sha256').update(bytes).digest('hex') };
      if (fault === 'fresh-file') delete meta.sha256Checksum;
      return json(meta);
    }
    const [a, z] = req.headers.range.slice(6).split('-').map(Number);
    res.writeHead(206, { 'Content-Range': `bytes ${a}-${z}/${bytes.length}` }).end(bytes.subarray(a, z + 1));
  };
  const server = tls ? createTLS(tls, handler) : createServer(handler);
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const base = 'http://127.0.0.1:' + server.address().port;
  return {
    calls, port: server.address().port,
    async store(bytes) {
      const child = spawn('bb', ['tests/chainsaw/langfuse/drive-http.bb', base, String(bytes.length)], {
        env: { PATH: process.env.PATH, TMPDIR: tmpdir() }, timeout: 90000, stdio: ['pipe', 'pipe', 'ignore'],
      });
      children.add(child);
      child.stdin.on('error', () => {});
      const exit = once(child, 'close');
      child.stdin.write(bytes);
      const output = child.stdout[Symbol.asyncIterator]();
      const first = await output.next();
      assert.deepEqual(first.value, Buffer.of(1));
      return async () => {
        child.stdin.end(Buffer.of(1));
        const parts = [];
        for await (const part of output) parts.push(part);
        assert.equal((await exit)[0], 0);
        return Buffer.concat(parts);
      };
    },
    async close() {
      for (const child of children) if (child.exitCode === null && !child.signalCode) child.kill();
      server.closeAllConnections();
      await new Promise(resolve => server.close(resolve));
    },
  };
}
