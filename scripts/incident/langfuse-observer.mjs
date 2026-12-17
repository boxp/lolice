import { supervise } from './langfuse-supervisor.mjs';
import { readdirSync, writeFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';

const hour = 3600000;
const root = '/work';
let passed = false;
try {
  if (readdirSync(root).length) throw Error();
  const time = Date.now() % (24 * hour);
  // Start the synthetic fixture only if its next-next midnight fits.
  const delay = time >= 23.75 * hour ? 25.5 * hour - time : 1.5 * hour - time;
  if (delay > 0) {
    console.log('synthetic observer waiting');
    await sleep(delay);
  }
  console.log('synthetic observer starting');
  passed = await supervise(root, '/code/langfuse-observe-child.mjs', 47 * hour);
} catch {
  passed = false;
}
const empty = readdirSync(root).length === 0;
const message = 'synthetic observer verified=' + passed + ' empty=' + empty;
writeFileSync('/dev/termination-log', message);
console.log(message);
process.exitCode = passed && empty ? 0 : 1;
