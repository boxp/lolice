// Synthetic Pod only. The network policy denies all ingress and egress.
import { assertNoTCP } from '../../../scripts/incident/langfuse-quiescent.mjs';
import { withArchive } from '../../../scripts/incident/langfuse-handoff.mjs';
import { restoreProbe } from '../../../scripts/incident/langfuse-minio-probe.mjs';

const [start, length, digest] = process.argv.slice(2);
const acquired = Number(start);
try {
  if (process.argv.length !== 5 || !Number.isSafeInteger(acquired) ||
      acquired > Date.now() || Date.now() >= acquired + 47 * 3600000) throw Error();
  assertNoTCP();
  await withArchive(process.stdin, Number(length), data =>
    restoreProbe(process.cwd(), '/tools/minio', '/app/worker/', true, data, acquired), digest);
} catch {
  process.exitCode = 1;
}
