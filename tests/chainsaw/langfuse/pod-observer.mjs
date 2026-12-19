// Fixed synthetic inputs. No mounted credentials or external endpoints.
import { createHash } from 'node:crypto';
import { readdirSync, writeFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import { probe } from '../../../scripts/incident/langfuse-minio-probe.mjs';
import { supervise } from '../../../scripts/incident/langfuse-supervisor.mjs';
import { assertNoTCP } from '../../../scripts/incident/langfuse-quiescent.mjs';
import { syntheticCapture } from './synthetic-capture.mjs';

const root = '/work', hour = 3600000;
let passed = false;
try {
  if (readdirSync(root).length) throw Error();
  const time = Date.now() % (24 * hour);
  const delay = time >= 23.75 * hour ? 25.5 * hour - time : 1.5 * hour - time;
  if (delay > 0) {
    console.log('synthetic observer waiting');
    await sleep(delay);
  }
  assertNoTCP();
  console.log('synthetic observer starting');
  await probe(root, '/tools/minio', '/app/worker/', true,
    syntheticCapture(root, '/tools/restic', true), async (data, acquired) => {
      assertNoTCP();
      if (readdirSync(root).length) throw Error();
      const digest = createHash('sha256').update(data).digest('hex');
      const remaining = acquired + 47 * hour - Date.now();
      if (remaining <= 0) throw Error();
      console.log('synthetic roundtrip verified, source removed');
      passed = await supervise(root, '/code/tests/chainsaw/langfuse/pod-restore.mjs', remaining, {
        data, args: [String(acquired), String(data.length), digest],
      });
    });
  assertNoTCP();
} catch {
  passed = false;
}
const empty = readdirSync(root).length === 0;
const message = 'synthetic observer verified=' + passed + ' empty=' + empty;
writeFileSync('/dev/termination-log', message);
console.log(message);
process.exitCode = passed && empty ? 0 : 1;
