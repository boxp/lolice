import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { mkdtempSync, writeFileSync, rmSync, cpSync, readdirSync, readFileSync, chmodSync } from 'node:fs';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { saveRestic, readRestic } from '../../../scripts/incident/langfuse-restic.mjs';

const binary = process.env.RESTIC_TEST_BINARY;
const root = process.env.RESTIC_TEST_TMPDIR;
const sha = b => createHash('sha256').update(b).digest('hex');

test('local synthetic restic repository: integrity, generation, key and digest boundaries', { skip: !binary || !root }, () => {
  const dir = mkdtempSync(join(root, 'restic-test-'));
  try {
    const passwordFile = join(dir, 'password'), wrong = join(dir, 'wrong');
    writeFileSync(passwordFile, 'synthetic password\n', { mode: 0o600 });
    writeFileSync(wrong, 'wrong synthetic password\n', { mode: 0o600 });
    const repository = join(dir, 'repository'), received = join(dir, 'received');
    const payload = randomBytes(1024 * 1024 + 7);
    const opts = { binary, repository, passwordFile };
    const receipt = saveRestic(payload, opts);
    assert.deepEqual(receipt, { sha256: sha(payload), length: payload.length });
    assert.throws(() => saveRestic(payload, opts));
    cpSync(repository, received, { recursive: true });
    const read = { binary, repository: received, passwordFile, ...receipt };
    assert.deepEqual(readRestic(read), payload);
    assert.throws(() => readRestic({ ...read, passwordFile: wrong }));
    assert.throws(() => readRestic({ ...read, sha256: '0'.repeat(64) }));
    assert.throws(() => readRestic({ ...read, length: receipt.length - 1 }));
    assert.throws(() => readRestic({ ...read, repository: join(dir, 'missing') }));
    const cmd = (...args) => {
      const result = spawnSync(binary, ['--no-cache', '-r', received, '--password-file', passwordFile, ...args], { env: { TMPDIR: dir }, input: payload });
      assert.equal(result.status, 0);
    };
    cmd('backup', '--stdin', '--stdin-filename', 'payload');
    assert.throws(() => readRestic(read));
    rmSync(received, { recursive: true });
    cpSync(repository, received, { recursive: true });
    const data = join(received, 'data');
    const pack = readdirSync(data, { recursive: true }).map(p => join(data, p)).find(p => { try { return readFileSync(p).length > 0; } catch { return false; } });
    const bytes = readFileSync(pack); chmodSync(pack, 0o600); bytes[0] ^= 1; writeFileSync(pack, bytes);
    assert.throws(() => readRestic(read));
    for (const input of [Buffer.alloc(0), Buffer.alloc(128 * 1024 * 1024 + 1), 'not a buffer'])
      assert.throws(() => saveRestic(input, { ...opts, repository: join(dir, 'invalid') }));
    assert.throws(() => saveRestic(payload, { ...opts, repository: 'relative' }));
  } finally { rmSync(dir, { recursive: true, force: true }); }
});

test('reject invalid input and configuration without invoking restic', () => {
  const opts = { binary: '/nonexistent', repository: '/nonexistent', passwordFile: '/nonexistent' };
  for (const data of [Buffer.alloc(0), Buffer.alloc(128 * 1024 * 1024 + 1), 'not a buffer'])
    assert.throws(() => saveRestic(data, opts));
  assert.throws(() => saveRestic(Buffer.of(1), { ...opts, repository: 'relative' }));
  assert.throws(() => readRestic({ ...opts, length: 1, sha256: 'invalid' }));
});
