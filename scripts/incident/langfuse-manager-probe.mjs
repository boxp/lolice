import { createHash, randomBytes } from 'node:crypto';
import { readFileSync, readdirSync, unlinkSync, writeFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import { manageTransfer } from './langfuse-manager.mjs';

const binary = '/tools/restic', parent = '/work', passwordFile = '/work/synthetic';
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
function check(condition) {
  if (!condition) throw new Error('invalid rehearsal');
}

async function rehearse(rejectRestore) {
  const input = randomBytes(rejectRestore ? 1024 : 32 * 1024 * 1024);
  const expected = hash(input);
  let stored, output, rejected = false;
  let writes = 0, reads = 0, restores = 0;
  try {
    await manageTransfer(input, {
      binary, parent, passwordFile,
      async transfer(bytes) {
        if (bytes.length) {
          check(++writes === 1 && bytes.subarray(0, 8).toString() === 'LFSEAL01');
          stored = Buffer.from(bytes);
          return Buffer.of(1);
        }
        check(++reads === 1 && input.every(b => b === 0));
        check(readdirSync(parent).join() === 'synthetic');
        return stored;
      },
      async restore(bytes) {
        output = bytes;
        check(++restores === 1 && hash(bytes) === expected);
        return Buffer.of(rejectRestore ? 0 : 1);
      },
    });
  } catch (error) {
    if (!rejectRestore || error.message !== 'missing acknowledgement') throw error;
    rejected = true;
  } finally {
    stored?.fill(0);
  }
  check(rejected === rejectRestore && writes === 1 && reads === 1 && restores === 1);
  check(output.every(b => b === 0) && readdirSync(parent).join() === 'synthetic');
}

try {
  check(hash(readFileSync(binary)) === 'c109579d3a1a4d26094bef5400ac5645fceb1043414c05f51b8fb48272001c72');
  check(readdirSync(parent).length === 0);
  writeFileSync(passwordFile, randomBytes(32).toString('hex'), { mode: 0o600, flag: 'wx' });
  try {
    await rehearse(false);
    await rehearse(true);
  } finally {
    unlinkSync(passwordFile);
  }
  check(readdirSync(parent).length === 0);
  const message = 'synthetic manager 32MiB verified, rejection checked, work empty';
  writeFileSync('/dev/termination-log', message);
  console.log(message);
  await sleep(30000);
} catch {
  process.exitCode = 1;
}
