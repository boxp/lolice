import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtempSync, rmSync } from 'node:fs';
import { join } from 'node:path';

// Linux only. All children of this synthetic worker stay in its process group.
export async function supervise(root, entry, limitMs) {
  const dir = mkdtempSync(join(root, 'isolated-'));
  let child, timer, aborted = false;
  function stop() {
    aborted = true;
    if (!child?.pid) return;
    try { process.kill(-child.pid, 'SIGKILL'); }
    catch (e) { if (e.code !== 'ESRCH') throw e; }
  }
  try {
    child = spawn(process.execPath, [entry], {
      cwd: dir, detached: true, env: { HOME: dir, TMPDIR: dir }, stdio: ['ignore', 'inherit', 'ignore'],
    });
    process.once('SIGTERM', stop);
    timer = setTimeout(stop, limitMs);
    const [code] = await once(child, 'exit');
    return code === 0 && !aborted;
  } finally {
    clearTimeout(timer);
    process.off('SIGTERM', stop);
    try { stop(); } finally { rmSync(dir, { recursive: true, force: true }); }
  }
}
