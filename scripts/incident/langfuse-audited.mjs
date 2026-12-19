// Closed rehearsal. Pass the original report and failure flag in-process.
import { restoreWindow } from './langfuse-expiry.mjs';
import { exchangeWhenReady } from './langfuse-channel.mjs';
import { auditPassed } from '../../argoproj/langfuse/files/langfuse-pod.mjs';
import { auditIndex } from './langfuse-events.mjs';
import { issueService } from './langfuse-issuer.mjs';
import { scopedCapture, scopedCaptureLocal } from './langfuse-scoped.mjs';

export function sendAudited(...args) {
  return send(scopedCaptureLocal, ...args);
}

// Only the existing audit process supplies root. Never send it to a helper.
export async function sendServiceAudit(channel, report, failed, { root, sdk, pin, patch, auditRows }) {
  const link = channel.link;
  if (link?.from !== 'capture' || link.to !== 'manager' || !link.host.startsWith('192.178.') ||
      !root?.accessKeyId || !root.secretAccessKey) throw Error('invalid audit binding');
  const issue = (now, policy, signal) => issueService(root, now, policy, signal);
  return send(scopedCapture, channel, 8443, report, failed, { sdk, pin, patch, auditRows, issue });
}

async function send(capture, channel, port, report, failed, options) {
  if (!auditPassed(report, failed)) throw Error('audit failed');
  const audited = auditIndex(options.auditRows, report.audit.s3.objects);
  const reply = await exchangeWhenReady(channel, port, () => {
    // Use the full 900s audit Job budget as a conservative rehearsal allowance.
    restoreWindow((options.now ?? Date.now)(), 900000);
    return capture({ ...options, auditOK: true, audited });
  });
  if (!reply.equals(Buffer.of(1))) throw Error('missing acknowledgement');
}
