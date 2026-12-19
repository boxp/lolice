// Closed rehearsal only. The dedicated API process owns the transports.
// Its caller supplies a private socket directory shared only with capture.
import { link, open, unlink } from 'node:fs/promises';
import { dirname, join } from 'node:path';
import { createPatch, createPodReader, createPublisher } from './langfuse-api.mjs';
import { publishRoutes } from './langfuse-peers.mjs';
import { servePermit } from './langfuse-local.mjs';

export async function startSidecar({ api, publication, permit, path, deadline }) {
  const patch = createPatch({ ...api, role: 'capture' });
  const lines = await publishRoutes({ ...publication, deadline,
    get: createPodReader(api), patch: createPublisher(api) });
  const server = await servePermit({ path, pin: permit, deadline, patch });
  try {
    const remove = await publishLocal(dirname(path), lines);
    let closing;
    return { lines, close: () => closing ??= server.close().finally(remove) };
  } catch {
    await server.close();
    throw Error('local publication failed');
  }
}

// The API process is the sole writer. Expose a complete, group-readable
// public projection without replacing a stale publication or symlink.
export async function publishLocal(dir, lines) {
  const tmp = join(dir, '.pending');
  const target = join(dir, 'capture-local');
  const file = await open(tmp, 'wx', 0o600);
  let published = false;
  try {
    try {
      await file.writeFile(lines);
      await file.chmod(0o440);
    } finally { await file.close(); }
    await link(tmp, target);
    published = true;
  } finally {
    try { await unlink(tmp); }
    catch (error) {
      if (published) await unlink(target);
      throw error;
    }
  }
  return () => unlink(target);
}
