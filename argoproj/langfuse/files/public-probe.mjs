import { createRequire } from 'node:module';
import { setTimeout as sleep } from 'node:timers/promises';
import { publishCapture } from './public-main.mjs';

try {
  const sdk = createRequire('/app/worker/')('@aws-sdk/client-s3/package.json').version;
  if (!/^3\.\d+\.\d+$/.test(sdk)) throw Error();
  console.log('sdk=' + sdk);
  publishCapture();
  await sleep(240000);
} catch { process.exitCode = 1; }
