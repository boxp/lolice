import { consumeOnce } from './langfuse-once.mjs';
import { listenChannel } from './langfuse-channel.mjs';
import { maxSealed as limit } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

// Every launch must use the same fixed store permit identity.
export function listenReceiver(options, { pin, patch }, store) {
  let readback;
  return listenChannel({ ...options, maxRequest: limit, maxResponse: limit }, async bytes => {
    if (!bytes.length && readback) {
      const fetch = readback;
      readback = undefined;
      return fetch();
    }
    if (bytes.length <= 68 || !bytes.subarray(0, 8).equals(Buffer.from('LFSEAL01'))) throw Error();
    await consumeOnce(pin, patch, 'store');
    const fetch = await store(bytes);
    if (typeof fetch !== 'function') throw Error();
    readback = fetch;
    return Buffer.of(1);
  });
}
