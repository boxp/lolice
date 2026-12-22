import test from 'node:test';
import assert from 'node:assert/strict';
import { scopedCapture, policy } from '../../../scripts/incident/langfuse-scoped.mjs';

const pin = { uid: 'fixture', resourceVersion: '10' };
const ack = { status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1',
  metadata: { name: 'langfuse-events-boxp-1285', namespace: 'langfuse', uid: pin.uid, resourceVersion: '11' },
  immutable: true, data: { state: 'ready', spent: 'true' } } };

for (const [fault, expected] of [
  ['audit', []], ['lost', ['patch']], ['issue', ['patch', 'issue']],
  ['list', ['patch', 'issue', 'list', 'destroy']],
]) test('stop without retry: ' + fault, async () => {
  const log = [];
  const patch = async () => {
    log.push('patch');
    if (fault === 'lost') throw Error('private');
    return ack;
  };
  const issue = async () => {
    log.push('issue');
    if (fault === 'issue') throw Error('private');
    return { accessKeyId: 'test', secretAccessKey: 'fake', sessionToken: 'token' };
  };
  const sdk = {
    S3Client: class {
      send() { log.push('list'); throw Error('private'); }
      destroy() { log.push('destroy'); }
    },
    ListObjectsV2Command: class {},
  };
  await assert.rejects(scopedCapture({ auditOK: fault !== 'audit', pin, patch, issue, sdk }),
    /^Error: scoped capture failed$/);
  assert.deepEqual(log, expected);
});

test('60 seconds maximum, no other actions or resources', () => {
  const limit = { DateLessThan: { 'aws:CurrentTime': '2026-12-17T00:01:00Z' } };
  assert.deepEqual(policy(Date.parse('2026-12-17T00:00:00.999Z')), {
    Version: '2012-10-17', Statement: [
      { Effect: 'Allow', Action: ['s3:ListBucket'], Resource: ['arn:aws:s3:::langfuse'],
        Condition: { ...limit, StringEquals: { 's3:prefix': ['events/'] } } },
      { Effect: 'Allow', Action: ['s3:GetObject'], Resource: ['arn:aws:s3:::langfuse/events/*'], Condition: limit },
    ],
  });
});
