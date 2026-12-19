import assert from 'node:assert/strict';
import { networkInterfaces } from 'node:os';
import { syntheticAudit } from './synthetic-audit.mjs';

assert.deepEqual(Object.keys(networkInterfaces()), ['lo']);
await syntheticAudit(process.env.RESTIC_TEST_TMPDIR);
