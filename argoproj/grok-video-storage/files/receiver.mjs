// BOXP-1368: Grok Build の動画 1 件ずつの受け口。
// 仕様: Obsidian Projects/grok-video-storage/spec.md（規則番号は 2 章）。
//
// - 外部用: S3 の署名付き PUT だけ。読取・一覧・削除の処理は存在しない。
// - 内部用: 読取トークン付きの一覧と取得だけ。
// - ログには結果の分類・バイト数・受理した UUID だけを出す。URL・クエリ・ヘッダは出さない。
//
// Babashka ではなく Node なのは、署名を確かめる前に本文を読まないため（bb の httpkit は本文を全部メモリに読んでから渡す）。
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const UUID = '[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}';
const QUERY_KEYS = ['X-Amz-Algorithm', 'X-Amz-Credential', 'X-Amz-Date', 'X-Amz-Expires', 'X-Amz-Signature', 'X-Amz-SignedHeaders', 'x-id'];
const SIGNED_HEADERS = 'content-type;host';
const CONTENT_TYPE = 'video/mp4';
const MAX_EXPIRES = 900;
const MAX_FUTURE_MS = 60_000;
const DRAIN_MS = 1000;

const hmac = (key, s) => crypto.createHmac('sha256', key).update(s).digest();
const sha256 = (s) => crypto.createHash('sha256').update(s).digest();
const same = (a, b) => crypto.timingSafeEqual(sha256(a), sha256(b));
const enc = (s) => encodeURIComponent(s).replace(/[!'()*]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`);

// クエリを 7 項目ちょうど 1 個ずつに限る（規則 3）。合わなければ null。
function parseQuery(raw) {
  const q = new Map();
  for (const part of raw.split('&')) {
    const i = part.indexOf('=');
    if (i < 0) return null;
    let k; let v;
    try { k = decodeURIComponent(part.slice(0, i)); v = decodeURIComponent(part.slice(i + 1)); } catch { return null; }
    if (!QUERY_KEYS.includes(k) || q.has(k)) return null;
    q.set(k, v);
  }
  return q.size === QUERY_KEYS.length ? q : null;
}

function parseDate(s) {
  const m = /^(\d{4})(\d\d)(\d\d)T(\d\d)(\d\d)(\d\d)Z$/.exec(s);
  return m ? Date.parse(`${m[1]}-${m[2]}-${m[3]}T${m[4]}:${m[5]}:${m[6]}Z`) : NaN;
}

export function createReceiver(o) {
  const { dir, host, bucket, region, accessKeyId, secretAccessKey, readToken } = o;
  for (const [k, v] of Object.entries({ dir, host, bucket, region, accessKeyId, secretAccessKey, readToken })) {
    if (!v) throw new Error(`missing setting: ${k}`);
  }
  const { maxBytes = 64 * 1024 ** 2, maxTotalBytes = 4 * 1024 ** 3, maxConcurrent = 2, now = Date.now, log = console.log } = o;
  const at = (kind, name = '') => path.join(dir, kind, name);
  const objectPath = new RegExp(`^/${bucket}/grok-videos/(${UUID})\\.mp4$`);
  const videoPath = new RegExp(`^/videos/(${UUID})\\.mp4$`);
  const videoFile = new RegExp(`^(${UUID})\\.mp4$`);

  for (const k of ['claims', 'videos', 'tmp']) fs.mkdirSync(at(k), { recursive: true, mode: 0o700 });
  // 前のプロセスが書きかけた分。使用済みの印は残っているので、その署名は使えないまま（規則 6）。
  for (const f of fs.readdirSync(at('tmp'))) fs.unlinkSync(at('tmp', f));

  const videos = () => fs.readdirSync(at('videos')).flatMap((f) => {
    const id = videoFile.exec(f)?.[1];
    if (!id) return [];
    const s = fs.statSync(at('videos', f));
    return [{ id, bytes: s.size, storedAt: s.mtime.toISOString() }];
  });
  let used = videos().reduce((n, v) => n + v.bytes, 0);
  let active = 0;

  const syncDir = (kind) => { const fd = fs.openSync(at(kind), 'r'); try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); } };

  // 応答を先に返し、届きかけの本文を短い間だけ読み捨ててから閉じる（中継が応答を受け取れるように）。
  const reply = (req, res, code, text, headers = {}) => {
    if (res.headersSent || res.destroyed) return;
    const body = Buffer.from(`${text}\n`);
    res.writeHead(code, { 'content-type': 'text/plain', 'content-length': body.length, 'cache-control': 'no-store', connection: 'close', ...headers });
    if (req.method === 'HEAD') res.flushHeaders(); else res.write(body);
    if (req.complete) { res.end(); return; }
    const timer = setTimeout(() => res.end(), DRAIN_MS);
    req.on('end', () => { clearTimeout(timer); res.end(); });
    req.on('error', () => {});
    req.on('close', () => clearTimeout(timer));
    req.resume();
  };

  // 規則 2〜5。合えば UUID、合わなければ null。
  const authorize = (req) => {
    const i = req.url.indexOf('?');
    if (i < 0) return null;
    const pathname = req.url.slice(0, i);
    const id = objectPath.exec(pathname)?.[1];
    const q = parseQuery(req.url.slice(i + 1));
    if (!id || !q || req.headers.host !== host || req.headers['content-type'] !== CONTENT_TYPE) return null;
    const date = q.get('X-Amz-Date');
    const issued = parseDate(date);
    const expires = q.get('X-Amz-Expires');
    if (!Number.isFinite(issued) || !/^[1-9]\d{0,2}$/.test(expires) || Number(expires) > MAX_EXPIRES) return null;
    if (issued - now() > MAX_FUTURE_MS || now() > issued + Number(expires) * 1000) return null;
    const scope = `${date.slice(0, 8)}/${region}/s3/aws4_request`;
    if (q.get('x-id') !== 'PutObject' || q.get('X-Amz-Algorithm') !== 'AWS4-HMAC-SHA256'
      || q.get('X-Amz-SignedHeaders') !== SIGNED_HEADERS || !same(q.get('X-Amz-Credential'), `${accessKeyId}/${scope}`)) return null;
    const query = QUERY_KEYS.filter((k) => k !== 'X-Amz-Signature').map((k) => `${enc(k)}=${enc(q.get(k))}`).join('&');
    const canonical = ['PUT', pathname, query, `content-type:${CONTENT_TYPE}`, `host:${host}`, '', SIGNED_HEADERS, 'UNSIGNED-PAYLOAD'].join('\n');
    const toSign = ['AWS4-HMAC-SHA256', date, scope, sha256(canonical).toString('hex')].join('\n');
    const key = [date.slice(0, 8), region, 's3', 'aws4_request'].reduce(hmac, `AWS4${secretAccessKey}`);
    return same(q.get('X-Amz-Signature'), hmac(key, toSign).toString('hex')) ? id : null;
  };

  // 使用済みの印。排他作成 1 回で、同時の PUT のうち 1 つだけが通る（規則 6）。
  const claim = (id) => {
    let fd;
    try { fd = fs.openSync(at('claims', id), 'wx', 0o600); } catch (e) { if (e.code === 'EEXIST') return false; throw e; }
    try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
    syncDir('claims');
    return true;
  };

  async function receive(req, id) {
    const tmp = at('tmp', id);
    const file = await fs.promises.open(tmp, 'wx', 0o600);
    const md5 = crypto.createHash('md5');
    let bytes = 0;
    let head = Buffer.alloc(0);
    try {
      for await (const chunk of req.iterator({ destroyOnReturn: false })) {
        bytes += chunk.length;
        if (bytes > maxBytes) return { code: 413, result: 'too-large' };
        if (head.length < 12) head = Buffer.concat([head, chunk.subarray(0, 12)]);
        md5.update(chunk);
        await file.writeFile(chunk);
      }
      if (!req.complete) return { code: 400, result: 'aborted' };
      if (head.length < 12 || head.toString('latin1', 4, 8) !== 'ftyp') return { code: 422, result: 'not-mp4' };
      await file.sync();
      fs.renameSync(tmp, at('videos', `${id}.mp4`));
      syncDir('videos');
      used += bytes;
      return { code: 200, result: 'stored', bytes, etag: `"${md5.digest('hex')}"` };
    } catch {
      return req.complete ? { code: 500, result: 'write-failed' } : { code: 400, result: 'aborted' };
    } finally {
      await file.close();
      fs.rmSync(tmp, { force: true });
    }
  }

  let reserved = 0;
  async function onExternal(req, res) {
    const refuse = (code, result) => { log(JSON.stringify({ side: 'external', code, result })); reply(req, res, code, result); };
    if (req.method !== 'PUT') return refuse(405, 'method-not-allowed');
    const id = authorize(req);
    if (!id) return refuse(403, 'forbidden');
    const declared = req.headers['content-length'] === undefined ? maxBytes : Number(req.headers['content-length']);
    if (declared > maxBytes) return refuse(413, 'too-large');
    if (fs.existsSync(at('claims', id))) return refuse(409, 'already-used');
    if (active >= maxConcurrent) return refuse(503, 'busy');
    if (used + reserved + declared > maxTotalBytes) return refuse(507, 'storage-full');
    if (!claim(id)) return refuse(409, 'already-used');
    active += 1; reserved += declared;
    try {
      if (req.headers.expect) res.writeContinue();
      const r = await receive(req, id);
      log(JSON.stringify({ side: 'external', code: r.code, result: r.result, id, bytes: r.bytes }));
      return reply(req, res, r.code, r.result, r.etag ? { etag: r.etag } : {});
    } finally {
      active -= 1; reserved -= declared;
    }
  }

  async function onInternal(req, res) {
    if (req.method !== 'GET') return reply(req, res, 405, 'method-not-allowed');
    if (req.url === '/healthz') return reply(req, res, 200, 'ok');
    if (!same(req.headers.authorization ?? '', `Bearer ${readToken}`)) return reply(req, res, 401, 'unauthorized');
    if (req.url === '/videos') return reply(req, res, 200, JSON.stringify({ usedBytes: used, videos: videos() }), { 'content-type': 'application/json' });
    const id = videoPath.exec(req.url)?.[1];
    const file = id && at('videos', `${id}.mp4`);
    if (!file || !fs.existsSync(file)) return reply(req, res, 404, 'not-found');
    log(JSON.stringify({ side: 'internal', code: 200, result: 'read', id }));
    res.writeHead(200, { 'content-type': CONTENT_TYPE, 'content-length': fs.statSync(file).size, 'cache-control': 'no-store' });
    return fs.createReadStream(file).on('error', () => res.destroy()).pipe(res);
  }

  const serve = (side, handler) => {
    const on = (req, res) => {
      req.on('error', () => {});
      handler(req, res).catch((e) => {
        log(JSON.stringify({ side, code: 500, result: 'error', kind: e?.code ?? e?.name }));
        reply(req, res, 500, 'error');
      });
    };
    const server = http.createServer({ headersTimeout: 10_000, requestTimeout: 600_000 }, on);
    server.on('checkContinue', on);
    server.setTimeout(60_000);
    server.maxConnections = 100;
    return server;
  };
  return { external: serve('external', onExternal), internal: serve('internal', onInternal) };
}

if (process.argv[1] && import.meta.url === pathToFileURL(fs.realpathSync(process.argv[1])).href) {
  const env = (k) => process.env[k];
  const secret = (k) => fs.readFileSync(path.join(env('SECRET_DIR'), k), 'utf8').trim();
  const r = createReceiver({
    dir: env('DATA_DIR'), host: env('PUBLIC_HOST'), bucket: env('BUCKET'), region: env('REGION'),
    accessKeyId: env('ACCESS_KEY_ID'), secretAccessKey: secret('secret-access-key'), readToken: secret('read-token'),
  });
  r.external.listen(8080);
  r.internal.listen(8081);
  console.log(JSON.stringify({ result: 'started' }));
  process.on('SIGTERM', () => { r.external.close(); r.internal.close(); setTimeout(() => process.exit(0), 20_000).unref(); });
}
