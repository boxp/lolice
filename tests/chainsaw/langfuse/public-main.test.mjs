import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, readdirSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { once } from 'node:events';
import { spawn, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

test('publish exactly one canonical capture record and nothing on invalid UID', t => {
  const cwd = mkdtempSync(tmpdir() + '/capture-');
  t.after(() => rmSync(cwd, { recursive: true }));
  mkdirSync(cwd + '/input');
  const script = fileURLToPath(new URL('../../../argoproj/langfuse/files/public-main.mjs', import.meta.url));
  const uid = '12345678-abcd-1234-abcd-123456789012';
  for (const POD_UID of ['bad', uid]) {
    const r = spawnSync(process.execPath, ['--input-type=module', '-e',
      'import { publishCapture } from ' + JSON.stringify(script) + '; try {publishCapture()} catch {process.exitCode=1}'],
      { cwd, env: { POD_UID, ROLE: 'capture' }, encoding: 'utf8', timeout: 5000 });
    assert.equal(r.stderr, '');
    if (POD_UID !== uid) {
      assert.equal(r.status, 1);
      assert.equal(r.stdout, '');
      assert.deepEqual(readdirSync(cwd + '/input'), []);
    } else {
      assert.equal(r.status, 0);
      assert.deepEqual(readdirSync(cwd + '/input'), ['public']);
      const line = readFileSync(cwd + '/input/public', 'utf8');
      assert.equal(r.stdout, line + '\n');
      const { cert } = JSON.parse(line);
      assert.match(cert, /^-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\n]+-----END CERTIFICATE-----\n$/);
      assert.equal(line, JSON.stringify({role: 'capture', uid, cert}));
    }
  }
});

test('helper running before the writer receives the identical public line', async t => {
  const cwd = mkdtempSync(tmpdir() + '/pair-');
  t.after(() => rmSync(cwd, { recursive: true }));
  mkdirSync(cwd + '/input');
  writeFileSync(cwd + '/termination', '');
  const dir = fileURLToPath(new URL('../../../argoproj/langfuse/files/', import.meta.url));
  const opts = { cwd, env: { ROLE: 'capture', POD_UID: '12345678-abcd-1234-abcd-123456789012' },
    encoding: 'utf8', timeout: 5000 };
  const reader = spawn(process.execPath, [dir + 'langfuse-public.mjs'], opts);
  const end = once(reader, 'close');
  const writer = spawnSync(process.execPath, ['--input-type=module', '-e',
    'import { publishCapture } from ' + JSON.stringify(dir + 'public-main.mjs') + '; publishCapture()'], opts);
  assert.deepEqual(await end, [0, null]);
  assert.equal(writer.status, 0);
  assert.equal(writer.stdout, readFileSync(cwd + '/termination', 'utf8') + '\n');
});
