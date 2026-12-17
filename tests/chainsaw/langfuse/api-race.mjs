// Run only through api-race.sh against its disposable loopback API.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createPatch } from '../../../scripts/incident/langfuse-api.mjs';
import { captureOnce } from '../../../scripts/incident/langfuse-once.mjs';

const pin = JSON.parse(readFileSync('pin'));
const ca = readFileSync('crt');
let starts = 0;
const attempt = () => captureOnce(pin, createPatch({
  serviceIP: '127.0.0.1', port: 6443, ca, token: 'test-reader', testOnly: true,
}), {
  list() { starts++; throw Error('stop before data access'); },
});
await Promise.all([assert.rejects(attempt()), assert.rejects(attempt())]);
assert.equal(starts, 1);
await assert.rejects(attempt());
assert.equal(starts, 1);
console.log('two concurrent launches plus stale replay: one listing started');
