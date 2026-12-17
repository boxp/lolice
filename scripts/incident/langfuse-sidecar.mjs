// Closed rehearsal only. The dedicated API process owns the transports.
// Its caller supplies a private socket directory shared only with capture.
import { createPatch, createPodReader, createPublisher } from './langfuse-api.mjs';
import { publishPinned } from './langfuse-peers.mjs';
import { servePermit } from './langfuse-local.mjs';

export async function startSidecar({ api, publication, permit, path, deadline }) {
  const patch = createPatch({ ...api, role: 'capture' });
  const lines = await publishPinned({ ...publication, deadline,
    get: createPodReader(api), patch: createPublisher(api) });
  const server = await servePermit({ path, pin: permit, deadline, patch });
  return { lines, close: () => server.close() };
}
