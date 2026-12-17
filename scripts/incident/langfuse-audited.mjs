// Closed rehearsal. Pass the original report and failure flag in-process.
import { exchangeWhenReady } from './langfuse-channel.mjs';
import { auditPassed } from '../../argoproj/langfuse/files/langfuse-pod.mjs';
import { auditIndex } from './langfuse-events.mjs';
import { scopedCapture } from './langfuse-scoped.mjs';

export async function sendAudited(channel, port, report, failed, options) {
  if (!auditPassed(report, failed)) throw Error('audit failed');
  const audited = auditIndex(options.auditRows, report.audit.s3.objects);
  const reply = await exchangeWhenReady(channel, port, () =>
    scopedCapture({ ...options, auditOK: true, audited }));
  if (!reply.equals(Buffer.of(1))) throw Error('missing acknowledgement');
}
