import { temporaryAccess } from '../../../scripts/incident/langfuse-access.mjs';
import { networkInterfaces } from 'node:os';
import assert from 'node:assert/strict';

assert.deepEqual(Object.keys(networkInterfaces()), ['lo']);
process.stdout.write(JSON.stringify(temporaryAccess()));
