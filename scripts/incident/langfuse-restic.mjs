// Local restic boundary. The caller controls transfer, cleanup and execution policy.
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdirSync, rmSync } from 'node:fs';
import { dirname, isAbsolute } from 'node:path';

const limit = 128 * 1024 * 1024;
const digest = data => createHash('sha256').update(data).digest('hex');
const validLength = n => Number.isSafeInteger(n) && n > 0 && n <= limit;
function paths({ binary, repository, passwordFile }) {
  if (![binary, repository, passwordFile].every(p => typeof p === 'string' && isAbsolute(p) && !p.includes('\0')))
    throw new Error('invalid local configuration');
}
function run({ binary, repository, passwordFile }, args, input, maxBuffer = 1024 * 1024) {
  const result = spawnSync(binary, ['--no-cache', '--repo', repository, '--password-file', passwordFile, ...args], {
    input, env: { TMPDIR: dirname(repository) }, maxBuffer, timeout: 120_000, killSignal: 'SIGKILL',
  });
  if (result.error || result.status !== 0) {
    result.stdout?.fill(0);
    throw new Error('restic operation failed');
  }
  return result.stdout;
}

export function saveRestic(payload, options) {
  if (!Buffer.isBuffer(payload) || !validLength(payload.length)) throw new Error('invalid payload');
  paths(options);
  try { mkdirSync(options.repository, { mode: 0o700 }); }
  catch { throw new Error('cannot create repository'); }
  try {
    run(options, ['init']);
    run(options, ['backup', '--stdin', '--stdin-filename', 'payload'], payload);
    return { sha256: digest(payload), length: payload.length };
  } catch {
    try { rmSync(options.repository, { recursive: true, force: true }); } catch { /* caller handles cleanup */ }
    throw new Error('restic operation failed');
  }
}

export function readRestic(options) {
  paths(options);
  if (!validLength(options.length) || typeof options.sha256 !== 'string' || !/^[0-9a-f]{64}$/.test(options.sha256))
    throw new Error('invalid verification');
  let payload;
  try {
    run(options, ['check', '--read-data', '--no-lock']);
    const snapshots = JSON.parse(run(options, ['snapshots', '--json', '--no-lock']).toString('utf8'));
    if (!Array.isArray(snapshots) || snapshots.length !== 1 || !/^[0-9a-f]{64}$/.test(snapshots[0].id))
      throw new Error('invalid snapshots');
    payload = run(options, ['dump', '--no-lock', snapshots[0].id, '/payload'], undefined, options.length + 1);
    if (payload.length !== options.length || digest(payload) !== options.sha256) throw new Error('verification failed');
    return payload;
  } catch {
    payload?.fill(0);
    throw new Error('restic verification failed');
  }
}
