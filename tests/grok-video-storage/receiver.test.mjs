// BOXP-1368: Grok Build 動画の受け口。
// 期待値は Obsidian Projects/grok-video-storage/spec.md の規則と例、操作列は Lean モデルの表 steps.txt、
// 署名の見本は Grok Build 1.0.116 が架空の鍵で実際に作った URL から取る（実装からは取らない）。
import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { createReceiver } from '../../argoproj/grok-video-storage/files/receiver.mjs';

const HOST = 'grok-video.b0xp.io';
const KEY = 'TESTKEYID';
const SECRET = 'test-secret-not-real';
const TOKEN = 'test-read-token';
const NOW = Date.UTC(2026, 11, 22, 5, 0, 0);
const mp4 = (n, fill) => Buffer.concat([Buffer.from([0, 0, 0, 24]), Buffer.from('ftypisom'), Buffer.alloc(n, fill)]);
const A = mp4(5000, 1);
const B = mp4(7000, 2);

const enc = (s) => encodeURIComponent(s).replace(/[!'()*]/g, (c) => '%' + c.charCodeAt(0).toString(16).toUpperCase());
const hmac = (k, s) => crypto.createHmac('sha256', k).update(s).digest();
const amz = (ms) => new Date(ms).toISOString().replace(/[-:]|\.\d{3}/g, '');
const target = (id) => `/grok-video/grok-videos/${id}.mp4`;

// AWS SigV4 のクエリ署名（公開仕様どおり）。
function sign({ id, method = 'PUT', at = NOW, expires = 900, secret = SECRET, key = KEY, host = HOST,
  type = 'video/mp4', signed = 'content-type;host', extra = {}, pathName = target(id) }) {
  const date = amz(at);
  const scope = `${date.slice(0, 8)}/auto/s3/aws4_request`;
  const q = { 'x-id': 'PutObject', 'X-Amz-Algorithm': 'AWS4-HMAC-SHA256', 'X-Amz-Credential': `${key}/${scope}`,
    'X-Amz-Date': date, 'X-Amz-Expires': String(expires), 'X-Amz-SignedHeaders': signed, ...extra };
  const query = Object.entries(q).filter(([, v]) => v !== undefined).map(([k, v]) => `${enc(k)}=${enc(v)}`).sort().join('&');
  const values = { 'content-type': type, host };
  const names = signed.split(';');
  const canonical = [method, pathName, query, ...names.map((n) => `${n}:${values[n]}`), '', signed, 'UNSIGNED-PAYLOAD'].join('\n');
  const toSign = ['AWS4-HMAC-SHA256', date, scope, crypto.createHash('sha256').update(canonical).digest('hex')].join('\n');
  const k = hmac(hmac(hmac(hmac(`AWS4${secret}`, date.slice(0, 8)), 'auto'), 's3'), 'aws4_request');
  return `${pathName}?${query}&X-Amz-Signature=${hmac(k, toSign).toString('hex')}`;
}

async function start(t, over = {}, dir = fs.mkdtempSync(path.join(os.tmpdir(), 'grok-video-'))) {
  const logs = [];
  const clock = { now: NOW };
  const r = createReceiver({ dir, host: HOST, bucket: 'grok-video', region: 'auto', accessKeyId: KEY, secretAccessKey: SECRET,
    readToken: TOKEN, now: () => clock.now, log: (l) => logs.push(l), ...over });
  await Promise.all([r.external, r.internal].map((s) => new Promise((ok) => s.listen(0, '127.0.0.1', ok))));
  const stop = () => Promise.all([r.external, r.internal].map((s) => new Promise((ok) => { s.close(ok); s.closeAllConnections(); })));
  const x = { dir, logs, clock, stop, ext: r.external.address().port, int: r.internal.address().port };
  if (t) t.after(async () => { await x.stop(); fs.rmSync(dir, { recursive: true, force: true }); });
  return x;
}

function send(port, { method = 'PUT', url, headers = {}, body }) {
  return new Promise((ok, ng) => {
    const q = http.request({ host: '127.0.0.1', port, method, path: url, agent: false,
      headers: { host: HOST, ...(method === 'PUT' ? { 'content-type': 'video/mp4' } : {}), ...(body ? { 'content-length': body.length } : {}), ...headers } }, (s) => {
      const b = []; s.on('data', (c) => b.push(c)); s.on('end', () => ok({ code: s.statusCode, body: Buffer.concat(b), headers: s.headers }));
      s.on('error', ng);
    });
    let answered = false;
    q.on('response', () => { answered = true; });
    q.on('error', (e) => { if (!answered) ng(e); });
    q.end(body);
  });
}
// 宣言した長さの途中で切断する。切る時機は経過時間ではなく、応答が届くか使用済みの印が新しくできた時（遅い環境でも結果が変わらないように）。
function cut(x, url, body) {
  return new Promise((ok) => {
    const before = files(x, 'claims').length;
    const deadline = Date.now() + 10_000;
    const s = net.connect(x.ext, '127.0.0.1');
    let got = '';
    s.on('data', (c) => { got += c; });
    s.on('close', () => ok(got ? Number(got.split(' ')[1]) : 'cut'));
    s.on('error', () => {});
    s.write(`PUT ${url} HTTP/1.1\r\nHost: ${HOST}\r\nContent-Type: video/mp4\r\nContent-Length: ${body.length}\r\n\r\n`);
    s.write(body.subarray(0, 100));
    const wait = setInterval(() => {
      if (!got && files(x, 'claims').length === before && Date.now() < deadline) return;
      clearInterval(wait); s.destroy();
    }, 2);
  });
}
const read = (x, id, token = TOKEN) => send(x.int, { method: 'GET', url: `/videos/${id}.mp4`, headers: token ? { authorization: `Bearer ${token}` } : {} });
const files = (x, d) => fs.readdirSync(path.join(x.dir, d));

test('Grok Build 1.0.116 が作った署名URLを受理する', async (t) => {
  const id = '8e32f857-2aac-4e72-893e-580829f395fb';
  const url = `/dummy-bucket/grok-videos/${id}.mp4?x-id=PutObject&X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=DUMMYACCESSKEY%2F20261222%2Fauto%2Fs3%2Faws4_request&X-Amz-Date=20261222T043830Z&X-Amz-Expires=900&X-Amz-SignedHeaders=content-type%3Bhost&X-Amz-Signature=2b601565cd7e899621ab2170353d7fb3ea86019722b3d53f348ef61ecc87e20d`;
  const x = await start(t, { host: 'uploads.invalid', bucket: 'dummy-bucket', accessKeyId: 'DUMMYACCESSKEY', secretAccessKey: 'dummysecretdummysecret',
    now: () => Date.UTC(2026, 11, 22, 4, 39, 0) });
  assert.equal((await send(x.ext, { url, headers: { host: 'uploads.invalid' }, body: A })).code, 200);
});

test('保存して内部から同じ中身を取得でき、同じURLの再使用は409', async (t) => {
  const x = await start(t); const id = crypto.randomUUID(); const url = sign({ id });
  assert.equal((await send(x.ext, { url, body: A })).code, 200);
  assert.deepEqual((await read(x, id)).body, A);
  assert.equal((await send(x.ext, { url, body: B })).code, 409);
  assert.equal((await send(x.ext, { url: sign({ id, at: NOW - 5000 }), body: B })).code, 409);
  assert.deepEqual((await read(x, id)).body, A);
  const list = JSON.parse((await send(x.int, { method: 'GET', url: '/videos', headers: { authorization: `Bearer ${TOKEN}` } })).body);
  assert.deepEqual(list.videos.map((v) => [v.id, v.bytes]), [[id, A.length]]);
});

test('同じURLの同時PUTは1回だけ成功する', async (t) => {
  const x = await start(t, { maxConcurrent: 8 }); const id = crypto.randomUUID(); const url = sign({ id });
  const codes = (await Promise.all(Array.from({ length: 8 }, () => send(x.ext, { url, body: A })))).map((r) => r.code).sort();
  assert.deepEqual(codes, [200, 409, 409, 409, 409, 409, 409, 409]);
});

test('Lean モデルの全操作列と一致する', async (t) => {
  const lines = fs.readFileSync(new URL('./steps.txt', import.meta.url), 'utf8').trim().split('\n');
  assert.equal(lines.length, 216);
  for (const line of lines) {
    const [evs, outs, last] = line.split('|');
    let x = await start(null); const id = crypto.randomUUID(); const url = sign({ id }); const got = [];
    for (const e of evs.split(' ')) {
      if (e === 'putA') got.push((await send(x.ext, { url, body: A })).code);
      if (e === 'putB') got.push((await send(x.ext, { url, body: B })).code);
      if (e === 'putCut') got.push(await cut(x, url, A));
      if (e === 'putBad') got.push((await send(x.ext, { url: sign({ id, secret: 'wrong' }), body: A })).code);
      if (e === 'extGet') got.push((await send(x.ext, { method: 'GET', url: sign({ id, method: 'GET' }) })).code);
      if (e === 'restart') { await x.stop(); x = await start(null, {}, x.dir); got.push('-'); }
    }
    const r = await read(x, id);
    const seen = r.code === 404 ? 'absent' : r.body.equals(A) ? 'A' : r.body.equals(B) ? 'B' : 'other';
    await x.stop(); fs.rmSync(x.dir, { recursive: true, force: true });
    assert.equal(`${got.join(' ')}|${seen}`, `${outs}|${last}`, line);
  }
});

test('PUT以外は署名があっても405、保存済みでも読めない', async (t) => {
  const x = await start(t); const id = crypto.randomUUID();
  await send(x.ext, { url: sign({ id }), body: A });
  for (const method of ['GET', 'HEAD', 'POST', 'DELETE', 'OPTIONS', 'PATCH']) {
    const r = await send(x.ext, { method, url: sign({ id, method }) });
    assert.equal(r.code, 405, method); assert.ok(!r.body.includes('ftyp'), method);
  }
  for (const url of ['/', '/videos', `/videos/${id}.mp4`, '/healthz', '/grok-video?list-type=2']) assert.equal((await send(x.ext, { method: 'GET', url })).code, 405, url);
  assert.deepEqual((await read(x, id)).body, A);
});

test('規則に合わないPUTは403で、使用済みの印も動画も残さない', async (t) => {
  const x = await start(t); const id = crypto.randomUUID(); const other = crypto.randomUUID();
  const good = sign({ id });
  const flip = good.slice(0, -1) + (good.endsWith('0') ? '1' : '0');
  const cases = {
    unsigned: target(id), flipped: flip, otherObject: good.replace(id, other), wrongKeyId: sign({ id, key: 'OTHER' }),
    getSignature: sign({ id, method: 'GET' }), otherHost: sign({ id, host: 'evil.example' }),
    expires901: sign({ id, expires: 901 }), expires0: sign({ id, expires: 0 }), expiresText: sign({ id, expires: '9e2' }), expiresNegative: sign({ id, expires: -1 }),
    old: sign({ id, at: NOW - 901000 }), future: sign({ id, at: NOW + 61000 }),
    hostOnly: sign({ id, signed: 'host' }), extraParam: sign({ id, extra: { partNumber: '1' } }), acl: sign({ id, extra: { acl: 'public-read' } }),
    noXid: sign({ id, extra: { 'x-id': undefined } }), duplicated: `${good}&X-Amz-Expires=900`, unsignedExtra: `${good}&a=b`,
    traversal: sign({ id, pathName: '/grok-video/grok-videos/../../x.mp4' }), otherPrefix: sign({ id, pathName: `/grok-video/other/${id}.mp4` }),
    notUuid: sign({ id, pathName: '/grok-video/grok-videos/a.mp4' }), upper: sign({ id, pathName: target('AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA') }),
    encoded: good.replace('/grok-videos/', '/grok-videos%2F'), badEscape: `${target(id)}?%zz=1`,
  };
  for (const [name, url] of Object.entries(cases)) assert.equal((await send(x.ext, { url, body: A })).code, 403, name);
  assert.equal((await send(x.ext, { url: good, headers: { 'content-type': 'text/html' }, body: A })).code, 403);
  assert.equal((await send(x.ext, { url: good, headers: { host: 'evil.example' }, body: A })).code, 403);
  assert.deepEqual([files(x, 'claims'), files(x, 'videos'), files(x, 'tmp')], [[], [], []]);
  assert.equal((await send(x.ext, { url: good, body: A })).code, 200);
});

test('期限の境界: 900秒ちょうどと未来60秒は受理', async (t) => {
  const x = await start(t);
  assert.equal((await send(x.ext, { url: sign({ id: crypto.randomUUID(), at: NOW - 900000 }), body: A })).code, 200);
  assert.equal((await send(x.ext, { url: sign({ id: crypto.randomUUID(), at: NOW + 60000 }), body: A })).code, 200);
  assert.equal((await send(x.ext, { url: sign({ id: crypto.randomUUID(), at: NOW - 2000, expires: 1 }), body: A })).code, 403);
});

test('不正な要求は本文を待たずに断る', async (t) => {
  const x = await start(t);
  const got = await new Promise((ok) => {
    const s = net.connect(x.ext, '127.0.0.1'); let b = '';
    s.on('data', (c) => { b += c; }); s.on('close', () => ok(b)); s.on('error', () => {});
    s.write(`PUT ${target(crypto.randomUUID())} HTTP/1.1\r\nHost: ${HOST}\r\nContent-Type: video/mp4\r\nContent-Length: 50000000\r\n\r\n`);
  });
  assert.match(got, /^HTTP\/1\.1 403 /);
});

test('大きさ・MP4・容量・同時数の上限', async (t) => {
  const x = await start(t, { maxBytes: 6000, maxTotalBytes: 12000, maxConcurrent: 1 });
  const id = crypto.randomUUID();
  assert.equal((await send(x.ext, { url: sign({ id }), body: B })).code, 413);
  assert.deepEqual(files(x, 'claims'), [], '長さの申告で断った分は使用済みにしない');
  // 長さを申告しない chunked は受信中に打ち切る。
  const chunked = crypto.randomUUID();
  const r = await send(x.ext, { url: sign({ id: chunked }), headers: { 'transfer-encoding': 'chunked' }, body: undefined }).catch(() => ({ code: 'cut' }));
  assert.equal(r.code, 422, '空の本文');
  const over = crypto.randomUUID();
  const o = await new Promise((ok) => {
    const q = http.request({ host: '127.0.0.1', port: x.ext, method: 'PUT', path: sign({ id: over }), agent: false, headers: { host: HOST, 'content-type': 'video/mp4', 'transfer-encoding': 'chunked' } }, (s) => { s.resume(); ok(s.statusCode); });
    q.on('error', () => {}); q.write(B); q.end();
  });
  assert.equal(o, 413);
  const text = crypto.randomUUID();
  assert.equal((await send(x.ext, { url: sign({ id: text }), body: Buffer.from('<html>not a video</html>') })).code, 422);
  assert.equal((await read(x, text)).code, 404);
  assert.deepEqual([files(x, 'videos'), files(x, 'tmp')], [[], []]);
  // 同時数: 1本を受信中に2本目を送る。
  const slow = crypto.randomUUID(); const second = crypto.randomUUID();
  const s = net.connect(x.ext, '127.0.0.1'); s.on('error', () => {});
  s.write(`PUT ${sign({ id: slow })} HTTP/1.1\r\nHost: ${HOST}\r\nContent-Type: video/mp4\r\nContent-Length: ${A.length}\r\n\r\n`); s.write(A.subarray(0, 10));
  while (!files(x, 'claims').includes(slow)) await new Promise((ok) => setTimeout(ok, 5));
  assert.equal((await send(x.ext, { url: sign({ id: second }), body: A })).code, 503);
  assert.ok(!files(x, 'claims').includes(second));
  await new Promise((ok) => { s.on('data', ok); s.write(A.subarray(10)); }); s.destroy();
  assert.deepEqual((await read(x, slow)).body, A);
  assert.equal((await send(x.ext, { url: sign({ id: second }), body: A })).code, 200);
  const full = crypto.randomUUID();
  assert.equal((await send(x.ext, { url: sign({ id: full }), body: A })).code, 507);
  assert.ok(!files(x, 'claims').includes(full));
});

test('再起動で書きかけを消し、その署名は使えないまま', async (t) => {
  const x = await start(t); const id = crypto.randomUUID();
  fs.writeFileSync(path.join(x.dir, 'claims', id), ''); fs.writeFileSync(path.join(x.dir, 'tmp', id), A);
  const y = await start(null, {}, x.dir);
  assert.deepEqual(files(y, 'tmp'), []);
  assert.equal((await send(y.ext, { url: sign({ id }), body: A })).code, 409);
  assert.equal((await read(y, id)).code, 404);
  await y.stop();
});

test('内部入口: トークン必須、読取だけ', async (t) => {
  const x = await start(t); const id = crypto.randomUUID();
  await send(x.ext, { url: sign({ id }), body: A });
  const auth = { authorization: `Bearer ${TOKEN}` };
  assert.equal((await send(x.int, { method: 'GET', url: '/healthz' })).code, 200);
  assert.equal((await read(x, id, null)).code, 401);
  assert.equal((await read(x, id, 'wrong')).code, 401);
  assert.equal((await send(x.int, { method: 'GET', url: '/videos' })).code, 401);
  for (const method of ['PUT', 'DELETE', 'POST']) assert.equal((await send(x.int, { method, url: `/videos/${id}.mp4`, headers: auth })).code, 405);
  assert.equal((await send(x.int, { method: 'GET', url: '/videos/../claims/x', headers: auth })).code, 404);
  assert.deepEqual((await read(x, id)).body, A);
});

test('ログと応答に署名・鍵・URLを出さない', async (t) => {
  const x = await start(t); const id = crypto.randomUUID(); const url = sign({ id }); const bodies = [];
  for (const q of [{ url, body: A }, { url, body: A }, { url: `${url}x`, body: A }, { method: 'GET', url }, { url: `/${'a'.repeat(20000)}?${url.split('?')[1]}`, body: A }]) {
    bodies.push(await send(x.ext, q).then((r) => JSON.stringify(r.headers) + r.body, () => ''));
  }
  await cut(x, sign({ id: crypto.randomUUID() }), A);
  await new Promise((ok) => setTimeout(ok, 50));
  const all = x.logs.join('\n') + bodies.join('\n');
  assert.ok(x.logs.some((l) => l.includes('stored')));
  for (const s of ['X-Amz', 'Signature', url.split('Signature=')[1], KEY, SECRET, TOKEN, 'grok-videos']) assert.ok(!all.includes(s), s);
});
