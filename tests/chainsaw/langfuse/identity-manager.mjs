// Synthetic public information exchange over the test runner's local IPC only.
import { once } from 'node:events';
import { X509Certificate } from 'node:crypto';
import { identity } from '../../../argoproj/langfuse/files/langfuse-identity.mjs';
import { listenChannel } from '../../../scripts/incident/langfuse-channel.mjs';

const [{ cert, pin }] = await once(process, 'message');
const manager = identity('manager');
let server;
try {
  server = await listenChannel({
    ...manager.channel('capture', Buffer.from(cert), pin),
    maxRequest: 16, maxResponse: 16, timeoutMs: 1500,
  }, data => Buffer.of(data[0] + 1));
  const stop = once(process, 'message');
  process.send({
    cert: manager.cert.toString(), pin: new X509Certificate(manager.cert).fingerprint256,
    port: server.port,
  });
  if ((await stop)[0] !== 'stop') throw Error('unexpected control message');
} finally {
  await server?.close();
  manager.dispose();
  process.disconnect();
}
