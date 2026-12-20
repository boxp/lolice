// BOXP-1285 operator step. Reads independently observed evidence on stdin and
// prints the capture plan for docs/project_docs/BOXP-1285/run.json. Public values only.
//   { plan, pods: [{role,before,after,stream,observed} x4], markers: {permit,store,peers} }
import { readFileSync } from 'node:fs';
import { managementRouteDigest } from './langfuse-peers.mjs';

const { plan, pods, markers } = JSON.parse(readFileSync(0, 'utf8'));
const expected = { permit: ['langfuse', 'langfuse-events-boxp-1285', { state: 'ready' }],
  store: ['codex-drive-backup', 'langfuse-store-boxp-1285', { state: 'ready' }],
  peers: ['codex-drive-backup', 'boxp-1285-public-peers', { ticket: 'BOXP-1285' }] };
if (plan.phase !== 'prepare') throw Error('already pinned');
const pins = Object.fromEntries(Object.entries(expected).map(([key, [namespace, name, data]]) => {
  const { metadata: meta, ...object } = markers[key];
  if (meta.namespace !== namespace || meta.name !== name || object.immutable || meta.deletionTimestamp ||
      JSON.stringify(object.data) !== JSON.stringify(data)) throw Error('unexpected marker ' + key);
  return [key, { uid: meta.uid, resourceVersion: meta.resourceVersion }];
}));
console.log(JSON.stringify({ ...plan, phase: 'capture', pins: { ...pins, digest: managementRouteDigest(pods) } }, null, 2));
