import test from 'node:test';
import assert from 'node:assert/strict';
import { checkMounts, checkReadOnly, completeProbe } from './socket-probe.mjs';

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
test('publish each fixed success line only after checks and close, then wait', async () => {
  for (const [role, line] of [
    ['api', 'api marker isolated, connections=2 synthetic-consume=1'],
    ['capture', 'capture marker isolated, EROFS=3 accepted=1 rejected=1'],
  ]) {
    const events = [];
    await completeProbe(role, async () => { events.push('checks', 'close'); }, {
      write: (path, data) => events.push(['write', path, data]),
      log: data => events.push(['stdout', data]),
      sleep: async ms => events.push(['sleep', ms]),
    });
    assert.deepEqual(events, ['checks', 'close', ['write', '/dev/termination-log', line + '\n'],
      ['stdout', line], ['sleep', 30000]]);
  }
});
test('check, close, or termination log failure prevents success output', async () => {
  for (const failure of ['check', 'close', 'write']) {
    const events = [];
    await assert.rejects(completeProbe('api', async () => {
      if (failure === 'check') throw Error();
      events.push('check');
      if (failure === 'close') throw Error();
      events.push('close');
    }, {
      write: () => { if (failure === 'write') throw Error(); events.push('write'); },
      log: () => events.push('stdout'),
      sleep: async () => events.push('sleep'),
    }));
    assert.ok(!events.includes('stdout'));
    assert.ok(!events.includes('sleep'));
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
