// BOXP-1285. Loaded into the existing audit process by retention.mjs. The root
// credential never leaves that process, and a skipped hour publishes nothing.
import { linkSync, unlinkSync, writeFileSync } from 'node:fs';
import { auditPassed } from '../../argoproj/langfuse/files/langfuse-pod.mjs';
import { maxArchive } from '../../argoproj/langfuse/files/langfuse-limits.mjs';
import { sendAudited, sendServiceAudit } from './langfuse-audited.mjs';
import { roleLink } from './langfuse-channel.mjs';
import { restoreWindow } from './langfuse-expiry.mjs';
import { issueLoopback } from './langfuse-issuer.mjs';
import { localPatch } from './langfuse-local.mjs';
import { awaitDownstream, runRole } from './langfuse-startup.mjs';
import { witnessAudit } from './langfuse-witness.mjs';

const minute = 60000;

// Written once under its final name, so a reader never sees a partial file.
export function placeFile(directory, name, data) {
  const pending = directory + '/.' + name;
  writeFileSync(pending, data, { flag: 'wx', mode: 0o444 });
  linkSync(pending, directory + '/' + name);
  unlinkSync(pending);
}

export function prepare(sdk, env = process.env, now = Date.now, clock = () => performance.now()) {
  const { CAPTURE_MODE: mode, CAPTURE_PERMIT, RUN_ROOT: root = '' } = env;
  if (!['synthetic', 'service'].includes(mode)) throw Error('invalid capture mode');
  const pin = JSON.parse(CAPTURE_PERMIT);
  const handoff = root + '/run/handoff', permit = root + '/run/boxp-1285';
  const witness = witnessAudit(sdk);
  return { S3Client: witness.S3Client, async finish(report, failed, credentials) {
    let stage = 'audit', result = 'skipped';
    try {
      if (!auditPassed(report, failed)) return;
      stage = 'window';
      restoreWindow(now(), 15 * minute);
      if (clock() > 8 * minute) return;
      stage = 'evidence';
      const auditRows = witness.rows();
      stage = 'publication';
      const deadline = clock() + 6 * minute;
      await runRole({ role: 'capture', env, deadline, directory: permit,
        async publish(line) {
          console.log(line);
          result = 'failed';
          placeFile(handoff, 'public', line);
        },
        async run({ peer, ips }) {
          stage = 'listeners';
          await awaitDownstream('capture', { peer, ips }, deadline);
          stage = 'transfer';
          const link = roleLink('capture', 'manager', ips);
          const channel = { ...peer('manager'), link, maxRequest: maxArchive, maxResponse: 1,
            timeoutMs: Math.floor(deadline - clock()) };
          const options = { sdk, pin, auditRows, patch: localPatch({ path: permit + '/permit.sock', deadline }) };
          if (mode === 'service')
            await sendServiceAudit(channel, report, failed, { ...options, root: credentials });
          else
            await sendAudited(channel, link.port, report, failed, { ...options,
              issue: (at, policy, signal) => issueLoopback(credentials, at, policy, signal) });
        } });
      result = 'done';
    } catch { /* The fixed line below is the only report. */ }
    finally {
      try { placeFile(handoff, 'done', result); } catch { /* The API container also has a deadline. */ }
      console.log('boxp-1285 capture=' + result + ' stage=' + stage);
    }
  } };
}
