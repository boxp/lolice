import { identity } from '../../../argoproj/langfuse/files/langfuse-identity.mjs';
import { publicLine } from '../../../argoproj/langfuse/files/langfuse-pod.mjs';

export const fixture = (role, id) => {
  const namespace = role === 'capture' ? 'langfuse' : 'codex-drive-backup';
  const name = 'test-' + role;
  const uid = 'a4612cfd-47b6-4621-92bc-79075588c57' + id;
  const container = role === 'capture' ? 'retention' : role;
  const cid = id.repeat(64);
  const pod = { metadata: { namespace, name, uid }, spec: { nodeName: 'worker' },
    status: { phase: 'Running', containerStatuses: [{ name: container, restartCount: 0,
      state: { running: {} }, containerID: 'cri-o://' + cid }] } };
  const stream = { namespace, pod: name, container, stream: 'stdout', node: 'worker',
    filename: '/var/log/containers/' + name + '_' + namespace + '_' + container + '-' + cid + '.log' };
  const local = identity(role);
  const line = publicLine(role, uid, local.cert);
  pod.status.containerStatuses.push({ name: 'boxp-1285-public', containerID: 'cri-o://' + 'f'.repeat(64),
    restartCount: 0, state: { terminated: { exitCode: 0, reason: 'Completed', message: line } } });
  return { local, args: { role, before: pod, after: structuredClone(pod), stream,
    observed: [line] } };
};

export const rehearsalIPs = Object.freeze({ capture: '127.0.1.2', manager: '127.0.1.3',
  transfer: '127.0.1.4', restore: '127.0.1.5', store: '127.0.1.6' });
