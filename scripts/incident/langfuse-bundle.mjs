// Only for an exclusively owned, quiescent repository freshly created by saveRestic.
import { createHash } from 'node:crypto';
import { lstatSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { maxSealed as bundleLimit } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

const hash = data => createHash('sha256').update(data).digest('hex');
function check(ok) {
  if (!ok) throw new Error('invalid restic bundle');
}
function validate(entries) {
  const names = new Set();
  const counts = new Map();
  for (const [name, bytes] of entries) {
    check(!names.has(name) && bytes.length > 0);
    names.add(name);
    const group = name.split('/')[0];
    if (name !== 'config') {
      const id = hash(bytes);
      check(['keys', 'index', 'snapshots', 'data'].includes(group));
      check(name === (group === 'data' ? 'data/' + id.slice(0, 2) : group) + '/' + id);
    }
    counts.set(group, (counts.get(group) ?? 0) + 1);
  }
  check(names.has('config') && counts.get('keys') === 1 && counts.get('snapshots') === 1 &&
    counts.has('index') && counts.has('data'));
}

// BOXP1285 followed by repeated u8 path length, u32be size, ASCII path, file bytes.
const magic = Buffer.from('BOXP1285');
export function packRepository(root) {
  const entries = [];
  let total = magic.length;
  function visit(relative) {
    const path = join(root, relative);
    const stat = lstatSync(path);
    if (stat.isDirectory()) {
      check(/^(?:|keys|snapshots|index|locks|data(?:\/[0-9a-f]{2})?)$/.test(relative));
      for (const child of readdirSync(path).sort()) visit(join(relative, child));
      return;
    }
    check(stat.isFile() && stat.nlink === 1 && entries.length < 1024 && relative.length <= 255);
    total += 5 + relative.length + stat.size;
    check(total <= bundleLimit);
    const bytes = readFileSync(path);
    check(bytes.length === stat.size);
    entries.push([relative, bytes]);
  }
  visit('');
  validate(entries);
  const parts = [magic];
  for (const [name, bytes] of entries) {
    const header = Buffer.alloc(5);
    header[0] = name.length;
    header.writeUInt32BE(bytes.length, 1);
    parts.push(header, Buffer.from(name), bytes);
  }
  return Buffer.concat(parts);
}

export function unpackRepository(bundle, expectedHash, target) {
  check(Buffer.isBuffer(bundle) && bundle.length <= bundleLimit && hash(bundle) === expectedHash &&
    bundle.subarray(0, magic.length).equals(magic));
  const entries = [];
  for (let pos = magic.length; pos < bundle.length;) {
    check(entries.length < 1024 && pos + 5 <= bundle.length);
    const start = pos + 5 + bundle[pos];
    const end = start + bundle.readUInt32BE(pos + 1);
    check(end <= bundle.length);
    entries.push([bundle.toString('latin1', pos + 5, start), bundle.subarray(start, end)]);
    pos = end;
  }
  validate(entries);
  mkdirSync(target, { mode: 0o700 });
  for (const [name, bytes] of entries) {
    const path = join(target, name);
    mkdirSync(dirname(path), { recursive: true, mode: 0o700 });
    writeFileSync(path, bytes, { flag: 'wx', mode: 0o600 });
  }
}
