import test from 'node:test';
import assert from 'node:assert/strict';
import { roleInputs, runRole } from '../../../scripts/incident/langfuse-startup.mjs';

const env = { POD_NAME: 'boxp-1285-store', POD_NAMESPACE: 'codex-drive-backup',
  POD_IP: '192.178.1.4', POD_UID: 'a4612cfd-47b6-4621-92bc-79075588c574' };
test('Downward API uses the four Pod fields and read-only projections', () => {
  for (const role of ['capture','manager','transfer','restore','store']) {
    const { env, volumeMounts } = roleInputs(role);
    assert.deepEqual(Object.fromEntries(env.map(x => [x.name, x.valueFrom.fieldRef.fieldPath])), {
      POD_NAME: 'metadata.name', POD_NAMESPACE: 'metadata.namespace', POD_IP: 'status.podIP', POD_UID: 'metadata.uid',
    });
    assert.deepEqual(volumeMounts, [{ name: role === 'capture' ? 'permit' : 'peers',
      mountPath: '/run/boxp-1285', readOnly: true }]);
  }
  assert.throws(() => roleInputs('admin'));
});
test('invalid Downward API values fail before publication', async () => {
  let published = 0;
  for (const change of [{ POD_NAME: 'boxp-1285-manager' }, { POD_NAMESPACE: 'langfuse' },
    { POD_IP: undefined }, { POD_IP: '127.0.0.1' }, { POD_UID: 'invalid' }]) {
    await assert.rejects(runRole({ role: 'store', env: { ...env, ...change },
      deadline: performance.now()+500, publish: () => published++ }));
  }
  assert.equal(published, 0);
});
test('publication failure stops before accessing peer files', async () => {
  await assert.rejects(runRole({ role: 'store', env, deadline: performance.now()+500,
    publish() { throw Error('publication interrupted'); } }), /publication interrupted/);
});
test('only capture uses a retention CronJob Pod name', async () => {
  const launch = name => runRole({ role: 'capture', deadline: performance.now()+1000,
    env: { ...env, POD_NAMESPACE: 'langfuse', POD_NAME: name },
    publish() { throw Error('reached publication'); } });
  await assert.rejects(launch('langfuse-retention-29960717-879vh'), /reached publication/);
  for (const name of ['boxp-1285-capture','other-29960717-879vh','langfuse-retention-1'])
    await assert.rejects(launch(name), /invalid role inputs/);
});
