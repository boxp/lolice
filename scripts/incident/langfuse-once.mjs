import { isDeepStrictEqual } from 'node:util';
import { captureEvents } from './langfuse-events.mjs';

const targets = { capture: ['langfuse', 'langfuse-events-boxp-1285'], store: ['codex-drive-backup', 'langfuse-store-boxp-1285'] };
const version = value => typeof value === 'string' && value.trim().length > 0;

// The caller must pin the same identity across all launches. The transport
// must send one live PATCH (no dry-run, retries, redirects or cached replies)
// and return only its authenticated response. Never infer success from GET.
// The mark is an added key: Git keeps {state: ready}, so self-heal has nothing to undo.
export async function consumeOnce(pin, patch, role) {
  try {
    if (typeof role !== 'string' || !Object.hasOwn(targets, role)) throw Error();
    const [namespace, name] = targets[role];
    const { uid, resourceVersion } = pin;
    if (!version(uid) || !version(resourceVersion)) throw Error();
    const { status, body } = await patch({
      method: 'PATCH', path: `/api/v1/namespaces/${namespace}/configmaps/${name}`,
      contentType: 'application/json-patch+json',
      body: [
        { op: 'test', path: '/metadata/uid', value: uid },
        { op: 'test', path: '/metadata/resourceVersion', value: resourceVersion },
        { op: 'test', path: '/data', value: { state: 'ready' } },
        { op: 'add', path: '/data/spent', value: 'true' },
        { op: 'add', path: '/immutable', value: true },
      ],
    });
    const meta = body.metadata;
    if (status !== 200 || body.kind !== 'ConfigMap' || body.apiVersion !== 'v1' ||
        meta.namespace !== namespace || meta.name !== name || meta.uid !== uid ||
        meta.deletionTimestamp != null || !version(meta.resourceVersion) ||
        meta.resourceVersion === resourceVersion || body.immutable !== true ||
        !isDeepStrictEqual(body.data, { state: 'ready', spent: 'true' })) throw Error();
  } catch {
    throw Error('one-time permit failed');
  }
}

export async function captureOnce(pin, patch, client) {
  try {
    await consumeOnce(pin, patch, 'capture');
    return await captureEvents(client);
  } catch {
    throw Error('one-time capture failed');
  }
}
