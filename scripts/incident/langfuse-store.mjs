import { authorize } from './langfuse-oauth.mjs';
import { storeDirect } from './langfuse-direct.mjs';
import { maxSealed } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

// Supply this callback only to listenReceiver, which consumes the pinned
// permit before invoking it. No credentials are read on listener startup.
export function dedicatedStore(readProjection, fixture, pins) {
  let used = false;
  return async bytes => {
    try {
      if (used || !Buffer.isBuffer(bytes) || bytes.length <= 68 || bytes.length > maxSealed ||
          !bytes.subarray(0, 8).equals(Buffer.from('LFSEAL01'))) throw Error();
      used = true;
      const request = await authorize(readProjection(), fixture, pins);
      return await storeDirect(bytes, request, 0);
    } catch { throw Error('Drive store failed'); }
  };
}
