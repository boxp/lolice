import test from 'node:test';
import assert from 'node:assert/strict';
import { checkMounts, checkReadOnly } from './socket-probe.mjs';

const fail = code => { throw Object.assign(Error(), { code }); };
test('require private marker and no default API credentials for each role', () => {
  for (const role of ['capture', 'api']) {
    const read = path => path === '/marker/' + role ? 'synthetic-' + role : fail('ENOENT');
    checkMounts(role, read);
    for (const extra of ['/marker/' + (role === 'api' ? 'capture' : 'api'), '/var/run/secrets/kubernetes.io/serviceaccount/token']) {
      assert.throws(() => checkMounts(role, path => path === extra ? 'present' : read(path)));
    }
    assert.throws(() => checkMounts(role, () => fail('ENOENT')));
    assert.throws(() => checkMounts(role, () => 'wrong'));
  }
});
test('all mutations must encounter a read-only mount, not just DAC denial', () => {
  const denied = () => fail('EROFS');
  checkReadOnly(denied, denied, denied);
  for (const code of [null, 'EACCES', 'ENOENT']) for (let i = 0; i < 3; i++) {
    const ops = [denied, denied, denied];
    ops[i] = () => code && fail(code);
    assert.throws(() => checkReadOnly(...ops));
  }
});
