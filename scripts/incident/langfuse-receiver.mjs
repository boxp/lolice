import { mkdir } from 'node:fs/promises';
import { join } from 'node:path';
import { listenChannel } from './langfuse-channel.mjs';

// Loopback rehearsal. All instances must share one trusted, stable parent.
// Never remove the marker while the ticket can still be started.
export function listenReceiver(options, parent, store) {
  let readback;
  const limit = 64 * 1024 * 1024;
  return listenChannel({ ...options, maxRequest: limit, maxResponse: limit }, async bytes => {
    if (!bytes.length && readback) {
      const fetch = readback;
      readback = undefined;
      return fetch();
    }
    if (bytes.length <= 68 || !bytes.subarray(0, 8).equals(Buffer.from('LFSEAL01'))) throw Error();
    await mkdir(join(parent, 'boxp-1285-spent'), { mode: 0o700 });
    const fetch = await store(bytes);
    if (typeof fetch !== 'function') throw Error();
    readback = fetch;
    return Buffer.of(1);
  });
}
