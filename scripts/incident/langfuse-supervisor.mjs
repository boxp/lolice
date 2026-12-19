import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtempSync, rmSync } from 'node:fs';
import { join } from 'node:path';

// Linux only. All children of this synthetic worker stay in its process group.
export async function supervise(root, entry, limitMs, { data, args = [] } = {}) {
  let dir, child, timer, aborted = false, delivery = true;
  function stop() {
    aborted = true;
    if (!child?.pid) return;
    try { process.kill(-child.pid, 'SIGKILL'); }
    catch (e) { if (e.code !== 'ESRCH') throw e; }
  }
  try {
    dir = mkdtempSync(join(root, 'isolated-'));
    child = spawn(process.execPath, [entry, ...args], {
      cwd: dir, detached: true, env: { HOME: dir, TMPDIR: dir }, stdio: [data === undefined ? 'ignore' : 'pipe', 'inherit', 'ignore'],
    });
    if (child.stdin) {
      child.stdin.on('error', () => { delivery = false; });
      child.stdin.end(data, error => { data.fill(0); if (error) delivery = false; });
    }
    process.once('SIGTERM', stop);
    timer = setTimeout(stop, limitMs);
    const [code] = await once(child, 'close');
    return code === 0 && !aborted && delivery;
  } finally {
    clearTimeout(timer);
    process.off('SIGTERM', stop);
    try { stop(); } finally {
      data?.fill(0);
      if (dir) rmSync(dir, { recursive: true, force: true });
    }
  }
}
