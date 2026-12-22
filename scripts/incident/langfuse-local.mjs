import net from 'node:net';
import { isDeepStrictEqual } from 'node:util';
import { consumeOnce } from './langfuse-once.mjs';

const failure = () => Error('local permit failed');
const validDeadline = deadline => Number.isFinite(deadline) && deadline < 900000 && performance.now() < deadline;
const limit = 65536;

// Each connection contains exactly one bounded JSON value, terminated by EOF.
function read(socket, deadline) {
  return new Promise((resolve, reject) => {
    let size = 0, chunks = [], done = false;
    const timer = setTimeout(() => finish(true), Math.max(0, deadline - performance.now()));
    function finish(error, value) {
      if (done) return;
      done = true; clearTimeout(timer);
      if (error) reject(failure()); else resolve(value);
    }
    socket.on('data', chunk => {
      size += chunk.length;
      if (size > limit) return finish(true);
      chunks.push(chunk);
    });
    socket.on('error', () => finish(true));
    socket.on('close', () => finish(true));
    socket.on('end', () => {
      try {
        if (!validDeadline(deadline)) throw failure();
        const data = Buffer.concat(chunks).toString('utf8');
        chunks = [];
        finish(false, JSON.parse(data));
      } catch { finish(true); }
    });
  });
}

export async function servePermit({ path, pin, patch, deadline }) {
  try {
    if (typeof path !== 'string' || !path || typeof patch !== 'function' || !validDeadline(deadline)) throw failure();
    if (typeof pin?.uid !== 'string' || !pin.uid.trim() ||
        typeof pin.resourceVersion !== 'string' || !pin.resourceVersion.trim()) throw failure();
    const pinned = { uid: pin.uid, resourceVersion: pin.resourceVersion };
    let used = false, closed = false;
    const connections = new Set();
    const server = net.createServer({ allowHalfOpen: true }, socket => {
      connections.add(socket);
      socket.on('close', () => connections.delete(socket));
      socket.on('error', () => {});
      (async () => {
        try {
          const input = await read(socket, deadline);
          let ack;
          await consumeOnce(pinned, async fixed => {
            // Use the same canonical request for validation and transmission.
            if (closed || used || !validDeadline(deadline) || !isDeepStrictEqual(input, fixed)) throw failure();
            used = true;
            const result = await patch({ ...fixed, remaining: deadline - performance.now() });
            if (!validDeadline(deadline)) throw failure();
            ack = result;
            return result;
          }, 'capture');
          if (closed || socket.destroyed || !validDeadline(deadline)) throw failure();
          const meta = ack.body.metadata;
          const safe = { status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1',
            metadata: { namespace: 'langfuse', name: 'langfuse-events-boxp-1285',
              uid: pinned.uid, resourceVersion: meta.resourceVersion },
            immutable: true, data: { state: 'ready', spent: 'true' } } };
          socket.end(JSON.stringify(safe));
        } catch { socket.destroy(); }
      })();
    });
    await new Promise((resolve, reject) => {
      server.once('error', reject);
      server.listen(path, () => { server.removeListener('error', reject); resolve(); });
    });
    server.on('error', () => {});
    if (!validDeadline(deadline)) {
      await new Promise(resolve => server.close(resolve));
      throw failure();
    }
    const timer = setTimeout(close, Math.ceil(deadline - performance.now()));
    function close() {
      return new Promise(resolve => {
        if (closed) return resolve();
        closed = true;
        clearTimeout(timer);
        for (const socket of connections) socket.destroy();
        server.close(() => resolve());
      });
    }
    return { close };
  } catch { throw failure(); }
}

export function localPatch({ path, deadline }) {
  if (typeof path !== 'string' || !path || !validDeadline(deadline)) throw failure();
  let used = false;
  return async input => {
    if (used || !validDeadline(deadline)) throw failure();
    used = true;
    try {
      const data = JSON.stringify(input);
      if (typeof data !== 'string' || Buffer.byteLength(data) > limit) throw failure();
      const socket = net.createConnection({ path, allowHalfOpen: true });
      try {
        const reply = read(socket, deadline);
        socket.on('connect', () => { if (validDeadline(deadline)) socket.end(data); else socket.destroy(); });
        const result = await reply;
        if (!validDeadline(deadline)) throw failure();
        return result;
      } finally { socket.destroy(); }
    } catch { throw failure(); }
  };
}
