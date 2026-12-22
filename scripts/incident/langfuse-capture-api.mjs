// BOXP-1285. The only capture-side process with an API token. It verifies the
// four management Pods, publishes once and passes on one permit request.
import { existsSync, readFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import { startSidecar } from './langfuse-sidecar.mjs';

const { RUN_ROOT: root = '', POD_UID: uid, POD_IP: ip, CAPTURE_PERMIT, CAPTURE_PEERS, CAPTURE_DIGEST } = process.env;
const handoff = root + '/run/handoff/', deadline = performance.now() + 850000;

async function arrived(...names) {
  while (performance.now() < deadline) {
    const name = names.find(name => existsSync(handoff + name));
    if (name) return name;
    await sleep(250);
  }
}

let stage = 'idle';
try {
  if (await arrived('done', 'public') === 'public') {
    stage = 'publish';
    const server = await startSidecar({
      api: { serviceIP: '10.96.0.1', ca: readFileSync(root + '/run/api/ca.crt'),
        token: readFileSync(root + '/run/api/token', 'utf8').trim() },
      publication: { pin: JSON.parse(CAPTURE_PEERS), uid, ip, digest: CAPTURE_DIGEST,
        localLine: readFileSync(handoff + 'public', 'utf8') },
      permit: JSON.parse(CAPTURE_PERMIT), path: root + '/run/boxp-1285/permit.sock', deadline,
    });
    stage = 'serving';
    try { await arrived('done'); } finally { await server.close(); }
    stage = 'closed';
  }
} catch { process.exitCode = 1; }
console.log('boxp-1285 api stage=' + stage);
