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

test('early child exit and setup failure erase input', async () => {
  const root = mkdtempSync(join(tmpdir(), 'handoff-early-'));
  try {
    const entry = join(root, 'worker.mjs');
    writeFileSync(entry, 'process.exit(0)');
    const data = Buffer.alloc(8 * 1024 ** 2, 37);
    assert.equal(await supervise(root, entry, 1500, { data }), false);
    assert.ok(data.every(b => !b));
    assert.deepEqual(readdirSync(root), ['worker.mjs']);
    const failed = Buffer.from('secret');
    await assert.rejects(supervise(join(root, 'missing'), entry, 1500, { data: failed }));
    assert.ok(failed.every(b => !b));
  } finally { rmSync(root, { recursive: true }); }
});

for (const mode of ['ok', 'kill', 'timeout']) test('pipe delivery and cleanup: ' + mode, async () => {
  const root = mkdtempSync(join(tmpdir(), 'handoff-'));
  try {
    const entry = join(root, 'worker.mjs');
    writeFileSync(entry, `
      import {writeFileSync} from 'node:fs';
      if (process.argv.length !== 3 || process.argv[2] !== 'fixture') process.exit(2);
      let size = 0;
      for await (const chunk of process.stdin) {
        if (chunk.some(b => b !== 37)) process.exit(3);
        size += chunk.length;
      }
      if (size !== 1048576) process.exit(4);
      writeFileSync('scratch','fixture');
      if ('${mode}' === 'kill') process.kill(process.pid,'SIGKILL');
      if ('${mode}' === 'timeout') setInterval(()=>{}, 100);
    `);
    const data = Buffer.alloc(1048576, 37);
    assert.equal(await supervise(root, entry, 1500, { data, args: ['fixture'] }), mode === 'ok');
    assert.ok(data.every(b => !b));
    assert.deepEqual(readdirSync(root), ['worker.mjs']);
  } finally { rmSync(root, { recursive: true }); }
});

test('parent erases pipe input before the worker finishes observing', async () => {
  const root = mkdtempSync(join(tmpdir(), 'handoff-wait-'));
  try {
    const entry = join(root, 'worker.mjs');
    writeFileSync(entry, `
      import { writeFileSync, existsSync } from 'node:fs';
      import { setTimeout as sleep } from 'node:timers/promises';
      for await (const chunk of process.stdin) chunk.fill(0);
      writeFileSync('../ready', '');
      while (!existsSync('../finish')) await sleep(10);
    `);
    const data = Buffer.alloc(65536, 37);
    const done = supervise(root, entry, 5000, { data });
    try {
      for (let i = 0; i < 200 && !readdirSync(root).includes('ready'); i++)
        await new Promise(resolve => setTimeout(resolve, 10));
      assert.ok(readdirSync(root).includes('ready'));
      assert.ok(data.every(b => !b));
    } finally {
      writeFileSync(join(root, 'finish'), '');
      assert.equal(await done, true);
    }
  } finally { rmSync(root, { recursive: true }); }
});
