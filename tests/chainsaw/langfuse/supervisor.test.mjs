import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { supervise } from '../../../scripts/incident/langfuse-supervisor.mjs';

for (const [name, code, ok] of [
  ['complete', '', true],
  ['interrupted', "process.kill(process.pid,'SIGKILL')", false],
  ['deadline', "setInterval(()=>{}, 100)", false],
]) test('synthetic work removed after ' + name, async () => {
  const root = mkdtempSync(join(tmpdir(), 'probe-'));
  try {
    const entry = join(root, 'worker.mjs');
    writeFileSync(entry, "import {writeFileSync} from 'node:fs';writeFileSync('fixture','test');" + code);
    assert.equal(await supervise(root, entry, 1500), ok);
    assert.deepEqual(readdirSync(root), ['worker.mjs']);
  } finally { rmSync(root, { recursive: true }); }
});
