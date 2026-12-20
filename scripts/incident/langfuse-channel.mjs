import { isIPv4 } from 'node:net';
import { setTimeout as sleep } from 'node:timers/promises';
import tls from 'node:tls';
import { X509Certificate } from 'node:crypto';

const failure = () => new Error('channel failure');

// The address book must come from independently checked Pod records.
// Never resolve names or bind a wildcard. Legacy local fixtures omit link.
const links = new WeakSet();
const routes = [
  ['capture', 'manager', 8443], ['manager', 'transfer', 8444],
  ['manager', 'restore', 8445], ['transfer', 'store', 8446],
];
export function roleLink(from, to, addresses) {
  const route = routes.find(([a, b]) => a === from && b === to);
  if (!route || !addresses || Reflect.ownKeys(addresses).length !== 5) throw failure();
  const ips = Object.fromEntries(['capture', 'manager', 'transfer', 'restore', 'store']
    .map(role => [role, Object.getOwnPropertyDescriptor(addresses, role)?.value]));
  const values = Object.values(ips);
  if (!isIPv4(ips.capture)) throw failure();
  const prefix = ips.capture.startsWith('127.') ? '127.' : '192.178.';
  if (new Set(values).size !== 5 || !values.every(ip => isIPv4(ip) && ip.startsWith(prefix)))
    throw failure();
  const link = Object.freeze({ from, to, source: ips[from], host: ips[to], port: route[2] });
  links.add(link);
  return link;
}

function checkLink(options, server, port) {
  const { link } = options;
  if (link === undefined) return;
  if (!links.has(link) || (!server && port !== link.port)) throw failure();
  const san = role => 'DNS:localhost, DNS:' + role + '.boxp-1285.invalid';
  if (new X509Certificate(options.cert).subjectAltName !== san(server ? link.to : link.from) ||
      new X509Certificate(options.ca).subjectAltName !== san(server ? link.from : link.to)) throw failure();
  return link;
}

function validate(options) {
  if (!options || !['ca', 'cert', 'key'].every(k => Buffer.isBuffer(options[k]) && options[k].length) ||
      typeof options.peerFingerprint !== 'string' || !/^(?:[0-9A-F]{2}:){31}[0-9A-F]{2}$/.test(options.peerFingerprint) ||
      !['maxRequest', 'maxResponse'].every(k => Number.isSafeInteger(options[k]) && options[k] >= 0 && options[k] <= 0xffffffff) ||
      !Number.isSafeInteger(options.timeoutMs) || options.timeoutMs < 1 || options.timeoutMs > 2147483647)
    throw failure();
}

function tlsOptions(options) {
  return { ca: options.ca, cert: options.cert, key: options.key, minVersion: 'TLSv1.3', maxVersion: 'TLSv1.3', rejectUnauthorized: true };
}

function verify(socket, fingerprint) {
  if (!socket.authorized) throw failure();
  const peer = socket.getPeerCertificate(true);
  if (!peer.raw) throw failure();
  const cert = new X509Certificate(peer.raw);
  if (!cert.checkHost('localhost', { subject: 'never', wildcards: false }) || cert.fingerprint256 !== fingerprint) throw failure();
}

function frame(data) {
  const header = Buffer.alloc(4);
  header.writeUInt32BE(data.length);
  return Buffer.concat([header, data]);
}

// Consume only a single length-prefixed message and never buffer beyond the limit.
function receive(socket, limit, onMessage) {
  let header = Buffer.alloc(0), length, chunks = [], size = 0, done = false;
  socket.on('data', data => {
    if (done) { socket.destroy(); return; }
    if (length === undefined) {
      const take = Math.min(4 - header.length, data.length);
      header = Buffer.concat([header, data.subarray(0, take)]);
      data = data.subarray(take);
      if (header.length < 4) return;
      length = header.readUInt32BE();
      if (length > limit) { socket.destroy(); return; }
    }
    if (data.length > length - size) { socket.destroy(); return; }
    if (data.length) { chunks.push(data); size += data.length; }
    if (size === length) {
      done = true;
      onMessage(Buffer.concat(chunks, size));
      chunks = [];
    }
  });
}

const readiness = 'boxp-1285-ready';

// A separate TLS negotiation cannot dispatch a zero-length storage read.
// Only a refusal before TCP connection can wait for a delayed projection.
export async function awaitListener(options, deadline) {
  checkOutgoing(options);
  const { host, source, port } = options.link;
  if (!Number.isFinite(deadline)) throw failure();
  const end = Math.min(deadline, performance.now() + options.timeoutMs);
  while (performance.now() < end) {
    const ready = await new Promise((resolve, reject) => {
      let connected = false, acknowledged = false;
      const socket = tls.connect({ ...tlsOptions(options), host, localAddress: source, port,
        servername: 'localhost', ALPNProtocols: [readiness] });
      const timer = setTimeout(() => socket.destroy(), Math.max(1, end - performance.now()));
      socket.once('connect', () => { connected = true; });
      socket.once('secureConnect', () => {
        try {
          verify(socket, options.peerFingerprint);
          if (socket.alpnProtocol !== readiness) throw failure();
        } catch { socket.destroy(); return; }
        socket.on('data', bytes => {
          if (acknowledged || !bytes.equals(Buffer.of(1))) return socket.destroy();
          acknowledged = true;
        });
        socket.once('end', () => {
          if (acknowledged && !socket.destroyed) resolve(true);
        });
      });
      socket.once('error', error => {
        if (!connected && error.code === 'ECONNREFUSED') resolve(false);
        else reject(failure());
      });
      socket.once('close', () => { clearTimeout(timer); reject(failure()); });
    });
    if (ready && performance.now() < end) return;
    await sleep(Math.min(100, Math.max(0, end - performance.now())));
  }
  throw failure();
}

export async function listenChannel(options, handler) {
  validate(options);
  const link = checkLink(options, true);
  if (typeof handler !== 'function') throw failure();
  const sockets = new Set();
  // One owner waits for this role's fixed number of business replies.
  // A local flush is not confirmation that the peer received the reply.
  let replies = 0, goal, waiter;
  function afterReplies(count) {
    if (!link || waiter || ![1,2].includes(count) || closing || replies > count) throw failure();
    goal = count;
    waiter = Promise.withResolvers();
    if (replies === goal) waiter.resolve();
    return waiter.promise;
  }
  let server;
  try {
    server = tls.createServer({ ...tlsOptions(options), requestCert: true,
      ...(link && { ALPNProtocols: [readiness] }) }, socket => {
      socket.on('error', () => socket.destroy());
      try { verify(socket, options.peerFingerprint); } catch { socket.destroy(); return; }
      if (socket.alpnProtocol === readiness) { socket.end(Buffer.of(1)); return; }
      if (options.signalReady === true) socket.write(Buffer.of(1));
      receive(socket, options.maxRequest, data => {
        Promise.resolve().then(() => handler(data)).then(result => {
          if (!Buffer.isBuffer(result) || result.length > options.maxResponse || socket.destroyed) { socket.destroy(); return; }
          socket.end(frame(result), error => {
            if (!error && !closing && ++replies === goal) waiter.resolve();
          });
        }, () => socket.destroy());
      });
    });
  } catch { throw failure(); }
  server.on('connection', socket => {
    sockets.add(socket);
    const timer = setTimeout(() => socket.destroy(), options.timeoutMs);
    socket.on('error', () => {});
    socket.on('close', () => { clearTimeout(timer); sockets.delete(socket); });
  });
  server.on('tlsClientError', () => {});
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(link?.port ?? 0, link?.host ?? '127.0.0.1', resolve);
  }).catch(() => { throw failure(); });
  server.on('error', () => {});
  let closing, deadline;
  const stopped = Promise.withResolvers();
  const close = () => closing ??= new Promise(resolve => {
    waiter?.reject(failure());
    clearTimeout(deadline);
    for (const socket of sockets) socket.destroy();
    server.close(() => { stopped.resolve(); resolve(); });
  });
  // Fixed-role listeners also expire if no client ever connects.
  if (link) deadline = setTimeout(close, options.timeoutMs);
  return { afterReplies, stopped: stopped.promise, port: server.address().port, get closed() { return !server.listening; }, close };
}

export async function exchange(options, port, payload) {
  validate(options);
  if (!Number.isInteger(port) || port < 1 || port > 65535 || !Buffer.isBuffer(payload) || payload.length > options.maxRequest) throw failure();
  return connect(options, port, (socket, respond) => { respond(); socket.write(frame(payload)); });
}

// Wait for the server to authenticate this client too. No payload preparation
// on TLS client rejection, malformed readiness or a silent peer.
export async function exchangeWhenReady(options, port, prepare) {
  validate(options);
  if (!Number.isInteger(port) || port < 1 || port > 65535 || typeof prepare !== 'function') throw failure();
  let inFlight;
  return connect(options, port, (socket, respond, reject) => {
    socket.once('data', async bytes => {
      if (!bytes.equals(Buffer.of(1)) || socket.destroyed) return reject();
      socket.on('data', reject);
      let payload;
      try {
        payload = await prepare();
        if (socket.destroyed || !Buffer.isBuffer(payload) || !payload.length || payload.length > options.maxRequest)
          throw failure();
        inFlight = payload;
        // Keep one bounded write in flight. Never copy the entire archive
        // into another frame or queue it all in TLS before draining.
        const header = Buffer.alloc(4);
        header.writeUInt32BE(payload.length);
        socket.write(header);
        for (let offset = 0; offset < payload.length; offset += 65536) {
          if (socket.destroyed) throw failure();
          const chunk = payload.subarray(offset, offset + 65536);
          if (offset + chunk.length === payload.length) {
            socket.off('data', reject);
            respond();
          }
          await new Promise((resolve, fail) => {
            const closed = () => fail(failure());
            socket.once('close', closed);
            socket.write(chunk, error => {
              socket.off('close', closed);
              if (error) fail(error); else resolve();
            });
          });
        }
      } catch { reject(); }
      finally {
        if (Buffer.isBuffer(payload)) payload.fill(0);
        inFlight = undefined;
      }
    });
  }).finally(() => {
    // Timeout may settle before the pending write's close callback.
    inFlight?.fill(0);
  });
}

function connect(options, port, start) {
  return new Promise((resolve, reject) => {
    let socket, settled = false;
    const finish = (error, result) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      socket?.destroy();
      if (error) reject(failure()); else resolve(result);
    };
    const timer = setTimeout(() => finish(true), options.timeoutMs);
    try {
      const link = checkLink(options, false, port);
      socket = tls.connect({ ...tlsOptions(options), host: link?.host ?? '127.0.0.1',
        localAddress: link?.source, port, servername: 'localhost' }, () => {
        try { verify(socket, options.peerFingerprint); } catch { finish(true); return; }
        const respond = () => receive(socket, options.maxResponse, result => finish(false, result));
        start(socket, respond, () => finish(true));
      });
      socket.on('error', () => finish(true));
      socket.on('close', () => finish(true));
      socket.on('end', () => finish(true));
    } catch { finish(true); }
  });
}

// Validate the outgoing channel before advertising readiness to an upstream peer.
export function checkOutgoing(options) {
  validate(options);
  if (!options.link) throw failure();
  checkLink(options, false, options.link.port);
}
