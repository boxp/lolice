// No source endpoint or external input. Generate synthetic objects locally.
import { probe, restoreProbe } from './langfuse-minio-probe.mjs';
import { captureEvents } from './langfuse-events.mjs';
import { randomBytes } from 'node:crypto';

export function isolated(root, minio, sdkPath, long) {
  return probe(root, minio, sdkPath, long, async ({ src, count }) => {
    for (let i = 0; i < count; i++) {
      await src.put({ Bucket: 'langfuse', Key: 'events/' + i,
        Body: randomBytes(4096), ContentType: 'application/json' });
    }
    return captureEvents(src);
  }, (data, acquired) => restoreProbe(root, minio, sdkPath, long, data, acquired));
}
