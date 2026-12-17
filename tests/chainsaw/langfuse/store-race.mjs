// Invoked in separate processes by api-race.sh inside the disposable network.
import { setTimeout as sleep } from 'node:timers/promises';
import { readFileSync, appendFileSync, mkdtempSync, rmSync } from 'node:fs';
import { X509Certificate } from 'node:crypto';
import { identities } from './channel-fixture.mjs';
import { createPatch } from '../../../scripts/incident/langfuse-api.mjs';
import { listenReceiver } from '../../../scripts/incident/langfuse-receiver.mjs';
import { exchange } from '../../../scripts/incident/langfuse-channel.mjs';

const dir = mkdtempSync('store-');
try {
  const keys = identities(dir, ['sender', 'receiver']);
  const options = (local, remote) => ({
    ...keys[local], peerFingerprint: new X509Certificate(keys[remote].cert).fingerprint256,
    timeoutMs: 10000, maxRequest: 1024, maxResponse: 1024,
  });
  const pin = JSON.parse(readFileSync('store-pin'));
  const send = createPatch({ role: 'store', serviceIP: '127.0.0.1', port: 6443,
    ca: readFileSync('crt'), token: 'test-store', testOnly: true });
  const patch = async request => {
    appendFileSync('attempts', 'patch\n');
    // Both fresh processes must reach admission before either can issue PATCH.
    for (let i = 0; i < 500 && readFileSync('attempts', 'utf8') === 'patch\n'; i++) await sleep(10);
    if (readFileSync('attempts', 'utf8') === 'patch\n') {
      appendFileSync('timeouts', 'timeout\n');
      throw Error();
    }
    return send(request);
  };
  const server = await listenReceiver(options('receiver', 'sender'), { pin, patch }, async () => {
    appendFileSync('starts', 'store\n');
    return async () => Buffer.of(1);
  });
  try {
    const data = Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(61)]);
    const response = await exchange(options('sender', 'receiver'), server.port, data).catch(() => null);
    if (response?.equals(Buffer.of(1))) appendFileSync('acks', 'ack\n');
  } finally {
    await server.close();
  }
} finally {
  rmSync(dir, { recursive: true });
}
