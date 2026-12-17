import { writeFileSync, renameSync } from 'node:fs';
import { identity } from './langfuse-identity.mjs';
import { publicLine } from './langfuse-pod.mjs';

export function publishCapture() {
  const local = identity('capture');
  try {
    const line = publicLine('capture', process.env.POD_UID, local.cert);
    writeFileSync('input/pending', line, { flag: 'wx', mode: 0o600 });
    renameSync('input/pending', 'input/public');
    console.log(line);
  } finally { local.dispose(); }
}
