// Synthetic input only. No credentials or source adapter are passed to the worker.
import { assertQuiescent } from './langfuse-quiescent.mjs';
import { withArchive } from './langfuse-handoff.mjs';
import { restoreProbe } from './langfuse-minio-probe.mjs';

const [minio, sdkPath, mode, start, length, digest] = process.argv.slice(2);
const acquired = Number(start);
try {
  if (process.argv.length !== 8 || !['short', 'long'].includes(mode) ||
      !Number.isSafeInteger(acquired) || acquired > Date.now() || Date.now() >= acquired + 47 * 3600000)
    throw Error();
  assertQuiescent();
  await withArchive(process.stdin, Number(length), data =>
    restoreProbe(process.cwd(), minio, sdkPath, mode === 'long', data, acquired), digest);
} catch {
  process.exitCode = 1;
}
