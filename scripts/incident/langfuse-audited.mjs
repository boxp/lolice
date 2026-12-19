// Closed rehearsal. Pass the original report and failure flag in-process.
import { restoreWindow } from './langfuse-expiry.mjs';
import { exchangeWhenReady } from './langfuse-channel.mjs';
import { auditPassed } from '../../argoproj/langfuse/files/langfuse-pod.mjs';
import { auditIndex } from './langfuse-events.mjs';
import { scopedCapture } from './langfuse-scoped.mjs';

export async function sendAudited(channel, port, report, failed, options) {
  if (!auditPassed(report, failed)) throw Error('audit failed');
  const audited = auditIndex(options.auditRows, report.audit.s3.objects);
  const reply = await exchangeWhenReady(channel, port, () => {
    // Use the full 900s audit Job budget as a conservative rehearsal allowance.
    restoreWindow((options.now ?? Date.now)(), 900000);
    return scopedCapture({ ...options, auditOK: true, audited });
  });
  if (!reply.equals(Buffer.of(1))) throw Error('missing acknowledgement');
}
