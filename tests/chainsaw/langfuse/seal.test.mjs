import { spawnSync } from 'node:child_process';
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { seal, unseal } from '../../../scripts/incident/langfuse-seal.mjs';

const root = mkdtempSync(join(tmpdir(), 'langfuse-seal-'));
const key = join(root, 'key');
const other = join(root, 'other');
writeFileSync(key, 'synthetic password\n');
writeFileSync(other, 'different password\n');
process.on('exit', () => rmSync(root, { recursive: true, force: true }));
const failure = (fn) => assert.throws(fn, { message: 'Seal operation failed' });

test('round trip, framing, randomness, and terminal line endings', () => {
  const input = Buffer.from('synthetic bundle\0bytes');
  const a = seal(input, key);
  const b = seal(input, key);
  assert.equal(a.subarray(0, 8).toString('ascii'), 'LFSEAL01');
  assert.equal(a.length, input.length + 68);
  assert.notDeepEqual(a, b);
  assert.deepEqual(unseal(a, key), input);
  writeFileSync(key, 'synthetic password\r\n');
  assert.deepEqual(unseal(a, key), input);
  writeFileSync(key, 'synthetic password');
  assert.deepEqual(unseal(a, key), input);
  assert.deepEqual(unseal(seal(Buffer.alloc(0), key), key), Buffer.alloc(0));
});

test('rejects wrong key, alteration, truncation and invalid input', () => {
  const ciphertext = seal(Buffer.from('synthetic'), key);
  failure(() => unseal(ciphertext, other));
  for (const offset of [0, 8, 40, 52, ciphertext.length - 1]) {
    const modified = Buffer.from(ciphertext);
    modified[offset] ^= 1;
    failure(() => unseal(modified, key));
  }
  for (const length of [0, 7, 51, 67, ciphertext.length - 1]) {
    failure(() => unseal(ciphertext.subarray(0, length), key));
  }
  failure(() => seal('not a buffer', key));
  failure(() => unseal('not a buffer', key));
  failure(() => seal(Buffer.alloc(104 * 1024 * 1024 - 67), key));
  failure(() => unseal(Buffer.alloc(104 * 1024 * 1024 + 1), key));
});

test('rejects empty or multiline passwords and hides file errors', () => {
  for (const password of ['', '\n', '\r\n', 'one\ntwo', 'one\rtwo', 'one\n\n', 'one\r']) {
    writeFileSync(key, password);
    failure(() => seal(Buffer.from('synthetic'), key));
  }
  failure(() => seal(Buffer.alloc(0), join(root, 'missing-secret-path')));
});

test('two broker chunks with synthetic Google, then authenticate and decrypt', () => {
  const password = join(root, 'pipe');
  writeFileSync(password, 'synthetic only');
  const input = Buffer.alloc(262163 - 68, 7);
  const result = spawnSync('bb', ['tests/chainsaw/langfuse/drive-test.bb', '--pipe'], {
    input: seal(input, password), timeout: 15000, env: { PATH: process.env.PATH, TMPDIR: tmpdir() },
  });
  assert.equal(result.status, 0);
  assert.deepEqual(unseal(result.stdout, password), input);
});
