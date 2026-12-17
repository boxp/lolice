import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { existsSync, linkSync, mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { packRepository, unpackRepository } from '../../../scripts/incident/langfuse-bundle.mjs';

const hash = data => createHash('sha256').update(data).digest('hex');
test('only a fresh, bounded, single-snapshot restic tree can cross the channel', t => {
  const parent = mkdtempSync(join(tmpdir(), 'bundle-'));
  t.after(() => rmSync(parent, { recursive: true, force: true }));
  const src = join(parent, 'src'), dst = join(parent, 'dst');
  mkdirSync(src);
  writeFileSync(join(src, 'config'), 'config');
  assert.throws(() => packRepository(src));
  for (const dir of ['keys', 'index', 'snapshots', 'data']) {
    const name = hash(dir);
    const path = join(src, dir, dir === 'data' ? name.slice(0, 2) : '');
    mkdirSync(path, { recursive: true });
    writeFileSync(join(path, name), dir);
  }
  const bytes = packRepository(src);
  const altered = Buffer.from(bytes);
  altered[altered.length - 1] ^= 1;
  assert.throws(() => unpackRepository(altered, hash(bytes), dst));
  for (const bad of [bytes.subarray(0, -1), Buffer.concat([bytes, bytes]),
    Buffer.from(bytes.toString('latin1').replace('config', '../bad'), 'latin1')]) {
    assert.throws(() => unpackRepository(bad, hash(bad), dst));
    assert.equal(existsSync(dst), false);
  }
  unpackRepository(bytes, hash(bytes), dst);
  assert.ok(packRepository(dst).equals(bytes));
  assert.throws(() => unpackRepository(bytes, hash(bytes), dst));
  const extra = join(src, 'extra');
  for (const make of [writeFileSync, symlinkSync, linkSync]) {
    if (make === writeFileSync) make(extra, 'secret');
    else make(join(src, 'config'), extra);
    assert.throws(() => packRepository(src));
    rmSync(extra);
  }
  writeFileSync(join(src, 'snapshots', hash('second')), 'second');
  assert.throws(() => packRepository(src));
});
