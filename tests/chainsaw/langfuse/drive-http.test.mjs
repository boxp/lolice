import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mockDrive } from './drive-http.mjs';

const counts = {
  'quota-changed': 3, 'redirect-GET': 1, 'redirect-POST': 4, 'redirect-PUT': 5,
  'lost-GET': 1, 'lost-POST': 4, 'lost-PUT': 5, ok: 7,
};
for (const [fault, count] of Object.entries(counts))
  test('broker HTTP ' + fault, async t => {
    const drive = await mockDrive(fault);
    t.after(() => drive.close());
    const data = Buffer.concat([Buffer.from('LFSEAL01'), Buffer.alloc(256)]);
    const pending = drive.store(data);
    const paths = ['GET /drive/v3/files/root', 'GET /drive/v3/about', 'GET /drive/v3/about',
      'POST /upload/drive/v3/files', 'PUT /session', 'GET /drive/v3/files/fixture_1', 'GET /drive/v3/files/fixture_1'];
    if (fault === 'ok') {
      const fetch = await pending;
      assert.deepEqual(drive.calls, paths.slice(0, 6));
      assert.deepEqual(await fetch(), data);
    } else await assert.rejects(pending);
    assert.deepEqual(drive.calls, paths.slice(0, count));
  });
