import test from 'node:test';
import assert from 'node:assert/strict';
import child from 'node:child_process';
import { syncBuiltinESMExports } from 'node:module';
import { readRestic } from '../../../scripts/incident/langfuse-restic.mjs';

for (const reason of ['partial', 'length', 'digest']) {
  test('discard dump on ' + reason + ' failure', t => {
    const bytes = Buffer.of(1, 2, 3);
    let dumps = 0;
    const stub = t.mock.method(child, 'spawnSync', (_, args) => {
      if (args.includes('check')) return { status: 0 };
      if (args.includes('snapshots')) return { status: 0, stdout: Buffer.from(JSON.stringify([{ id: 'a'.repeat(64) }])) };
      assert.ok(args.includes('dump'));
      dumps++;
      return { status: reason === 'partial' ? 1 : 0, stdout: bytes };
    });
    syncBuiltinESMExports();
    try {
      assert.throws(() => readRestic({ binary: '/unused', repository: '/repo', passwordFile: '/key',
        length: reason === 'length' ? 4 : 3, sha256: '0'.repeat(64) }), /restic verification failed/);
      assert.equal(dumps, 1);
      assert.deepEqual(bytes, Buffer.alloc(3));
    } finally {
      stub.mock.restore();
      syncBuiltinESMExports();
    }
  });
}
