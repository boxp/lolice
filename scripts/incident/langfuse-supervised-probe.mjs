import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { supervise } from './langfuse-supervisor.mjs';
import { probe } from './langfuse-minio-probe.mjs';

const entry = fileURLToPath(new URL('./langfuse-restore-child.mjs', import.meta.url));

export function supervisedProbe(root, minio, sdkPath, long, acquire, count) {
  return probe(root, minio, sdkPath, long, acquire, async (data, acquired) => {
    const digest = createHash('sha256').update(data).digest('hex');
    const remaining = acquired + 47 * 3600000 - Date.now();
    if (remaining <= 0 || !await supervise(root, entry, Math.min(remaining, long ? Infinity : 300000), {
      data, args: [minio, sdkPath, long ? 'long' : 'short', String(acquired), String(data.length), digest],
    })) throw Error('isolated restore failed');
  }, count);
}
