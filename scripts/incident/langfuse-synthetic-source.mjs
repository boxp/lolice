// BOXP-1285 rehearsal only. Runs the real hourly job, unchanged, against a
// disposable MinIO and a stub ClickHouse, all on this Pod's loopback.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { createServer } from 'node:http';
import { readdirSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { probe } from './langfuse-minio-probe.mjs';

const { RUN_ROOT: root = '', SDK_ROOT: sdkRoot = '/app/worker/' } = process.env;
const work = root + '/work', Bucket = 'langfuse';
const objects = Number(process.env.SOURCE_OBJECTS), bytes = Number(process.env.SOURCE_BYTES);
let captured = false;
try {
  assert.ok(objects > 0 && bytes > 0 && !readdirSync(work).length);
  const stub = createServer((request, response) => {
    let sql = '';
    request.on('data', chunk => { sql += chunk; }).on('end', () => response.end(sql.includes('FORMAT JSONEachRow') ? '' :
      '{"data":[{"traces":1,"rows":1,"n":1,"oldest_age_hours":1,"service_name":"synthetic"}]}'));
  }).listen(18123, '127.0.0.1');
  await once(stub, 'listening');
  await probe(work, root + '/tools/minio', sdkRoot, false, async ({ src, credentials }) => {
    const put = Key => src.put({ Bucket, Key, Body: randomBytes(bytes), ContentType: 'application/json' });
    for (let i = 0; i < objects; i++) await put('events/' + String(i).padStart(4, '0'));
    await put('other');
    console.log('synthetic source ready');
    const child = spawn(process.execPath, [root + '/code/argoproj/langfuse/files/retention.mjs'], {
      stdio: ['ignore', 'pipe', 'inherit'], env: { ...process.env, MINIO_ROOT_PASSWORD: credentials.secretAccessKey,
        S3_ENDPOINT: 'http://127.0.0.1:19000', CLICKHOUSE_URL: 'http://127.0.0.1:18123', LANGFUSE_URL: 'http://127.0.0.1:1' },
    });
    const exit = once(child, 'exit');
    // Objects keep arriving between the audit and the capture, as in production.
    let late = 0, writing = Promise.resolve();
    const timer = setInterval(() => { writing = writing.then(() => put('events/late-' + late++)); }, 3000);
    try {
      for await (const line of createInterface({ input: child.stdout })) {
        console.log(line);
        if (line === 'boxp-1285 capture=done stage=transfer') captured = true;
      }
      assert.deepEqual(await exit, [0, null]);
    } finally { clearInterval(timer); await writing; }
    assert.ok(late > 0);
  }, async () => {}, objects);
  stub.close();
} catch { captured = false; }
const empty = readdirSync(work).length === 0;
console.log('synthetic source captured=' + captured + ' empty=' + empty);
process.exit(captured && empty ? 0 : 1);
