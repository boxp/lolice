import { authorize } from './langfuse-oauth.mjs';
import { storeDirect } from './langfuse-direct.mjs';
import { maxSealed } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

// Supply this callback only to listenReceiver, which consumes the pinned
// permit before invoking it. No credentials are read on listener startup.
export function dedicatedStore(readProjection, fixture, pins) {
  let used = false;
  return async bytes => {
    let stage = 'input';
    try {
      if (used || !Buffer.isBuffer(bytes) || bytes.length <= 68 || bytes.length > maxSealed ||
          !bytes.subarray(0, 8).equals(Buffer.from('LFSEAL01'))) throw Error();
      used = true;
      stage = 'token';
      const request = await authorize(readProjection(), fixture, pins);
      return await storeDirect(bytes, request, 0);
    } catch (error) {
      // Keep only the fixed stage and status number from storeDirect (BOXP-1347).
      const failed = Error('Drive store failed');
      failed.stage = typeof error?.stage === 'string' ? error.stage : stage;
      failed.status = Number.isInteger(error?.status) ? error.status : 'none';
      if (failed.stage === 'session' && typeof error?.part === 'string') failed.part = error.part;
      throw failed;
    }
  };
}
