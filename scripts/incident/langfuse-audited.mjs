// Closed rehearsal. Pass the original report and failure flag in-process.
import { exchangeWhenReady } from './langfuse-channel.mjs';
import { auditPassed } from '../../argoproj/langfuse/files/langfuse-pod.mjs';
import { scopedCapture } from './langfuse-scoped.mjs';

export async function sendAudited(channel, port, report, failed, options) {
  const reply = await exchangeWhenReady(channel, port, () =>
    scopedCapture({ ...options, auditOK: auditPassed(report, failed) }));
  if (!reply.equals(Buffer.of(1))) throw Error('missing acknowledgement');
}
