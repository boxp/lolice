import { test } from 'node:test';
import assert from 'node:assert/strict';
import { eligible, policy, verify } from '../../../argoproj/langfuse/files/temporary-read.mjs';

const start = Date.parse('2026-12-16T17:17:00Z');
const host = 'langfuse-retention-29957357-abc12';
test('only the scheduled pod within two minutes', () => {
  for (const ms of [-1, 120000, 3600000]) assert.equal(eligible(host, start + ms), false);
  assert.equal(eligible(host, start), true);
  assert.equal(eligible('langfuse-retention-29957297-abc12', start), false);
  assert.equal(eligible(host, start + 119999), true);
  assert.equal(eligible('retention-manual-abc12', start), false);
  assert.equal(eligible(host, start, 'http://elsewhere'), false);
});
test('prefix, actions and absolute cutoff', () => {
  const date = { DateLessThan: { 'aws:CurrentTime': '2026-12-16T17:17:15Z' } };
  assert.deepEqual(policy(start), { Version: '2012-10-17', Statement: [
    { Effect: 'Allow', Action: ['s3:ListBucket'], Resource: ['arn:aws:s3:::langfuse'],
      Condition: { ...date, StringEquals: { 's3:prefix': ['events/'] } } },
    { Effect: 'Allow', Action: ['s3:GetObject'], Resource: ['arn:aws:s3:::langfuse/events/*'], Condition: date },
  ] });
});
test('verify allows and denials, fail closed on empty, unexpected allow or transport error', async () => {
  const denied = { name: 'AccessDenied', $metadata: { httpStatusCode: 403 } };
  const answers = [{ Contents: [{ Key: 'events/a' }] }, {}, denied, denied, denied];
  const run = async (values) => {
    const calls = [];
    await verify(async (op, args) => {
      calls.push([op, args]);
      const v = values.shift();
      if (v.name) throw v;
      return v;
    }, async () => { calls.push('wait'); });
    return calls;
  };
  const list = ['list', { Bucket: 'langfuse', Prefix: 'events/', MaxKeys: 1 }];
  const head = ['head', { Bucket: 'langfuse', Key: 'events/a' }];
  assert.deepEqual(await run([...answers]), [list, head,
    ['list', { Bucket: 'langfuse', Prefix: 'other/', MaxKeys: 1 }], 'wait', list, head]);
  for (const [i, replacement] of [[0, {}], [0, { Contents: [{ Key: 'other/a' }] }],
    [1, denied], [2, {}], [3, {}], [4, {}], [3, new Error()], [4, new Error()]]) {
    await assert.rejects(run(answers.with(i, replacement)));
  }
});
