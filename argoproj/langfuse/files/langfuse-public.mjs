// Run with cwd containing only the read-only public record and the kubelet
// termination file. The main container publishes by atomic rename.
import { openSync, closeSync, readSync, writeFileSync, constants } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import { publicLine } from './langfuse-pod.mjs';
import { publicWaitMs } from './langfuse-limits.mjs';

async function publish() {
  const deadline = performance.now() + publicWaitMs;
  while (performance.now() < deadline) {
    let fd;
    try {
      fd = openSync('input/public', constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    } catch (e) {
      if (e.code !== 'ENOENT') throw e;
      await sleep(250);
      continue;
    }
    try {
      const data = Buffer.alloc(2049);
      const size = readSync(fd, data);
      if (!size || size > 2048 || readSync(fd, Buffer.alloc(1))) throw Error();
      const raw = data.subarray(0, size);
      const { cert } = JSON.parse(raw.toString());
      if (typeof cert !== 'string') throw Error();
      const line = publicLine(process.env.ROLE, process.env.POD_UID, Buffer.from(cert));
      if (!raw.equals(Buffer.from(line))) throw Error();
      writeFileSync('termination', line, { flag: constants.O_WRONLY | constants.O_TRUNC | constants.O_NOFOLLOW });
      return;
    } finally { closeSync(fd); }
  }
  throw Error();
}
try { await publish(); } catch { process.exitCode = 1; }
