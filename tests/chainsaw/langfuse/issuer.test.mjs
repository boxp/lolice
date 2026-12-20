import test from 'node:test';
import assert from 'node:assert/strict';
import { issueService } from '../../../scripts/incident/langfuse-issuer.mjs';
import { scopedCapture, scopedCaptureLocal, policy } from '../../../scripts/incident/langfuse-scoped.mjs';

const now = Date.parse('2026-12-17T00:00:00Z');
const root = { accessKeyId: 'synthetic', secretAccessKey: 'synthetic-secret' };

test('issuer pins service, policy and redirect behavior', async () => {
  const original = globalThis.fetch;
  let request;
  globalThis.fetch = async (url, options) => {
    request = { url, options };
    return { ok: true, text: async () => '<AccessKeyId>a</AccessKeyId><SecretAccessKey>b</SecretAccessKey><SessionToken>c</SessionToken>' };
  };
  try {
    assert.deepEqual(await issueService(root, now, policy(now), AbortSignal.timeout(1000)),
      { accessKeyId: 'a', secretAccessKey: 'b', sessionToken: 'c' });
    assert.equal(request.url, 'http://10.100.21.89:9000');
    assert.equal(request.options.redirect, 'error');
    assert.deepEqual(JSON.parse(new URLSearchParams(request.options.body).get('Policy')), policy(now));
    await assert.rejects(issueService(root, now, { Version: '2012-10-17', Statement: [] }, AbortSignal.timeout(1000)));
  } finally { globalThis.fetch = original; }
});

for (const [capture, endpoint] of [[scopedCapture, 'http://10.100.21.89:9000'], [scopedCaptureLocal, 'http://127.0.0.1:19000']]) {
  test('SDK pins ' + endpoint, async () => {
    let options;
    const pin = { uid: 'fixture', resourceVersion: '10' };
    const patch = async () => ({ status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1', metadata: {
      name: 'langfuse-events-boxp-1285', namespace: 'langfuse', uid: pin.uid, resourceVersion: '11' }, immutable: true, data: { state: 'ready', spent: 'true' } } });
    const sdk = { S3Client: class { constructor(o) { options = o; } send() { throw Error(); } destroy() {} }, ListObjectsV2Command: class {} };
    await assert.rejects(capture({ auditOK: true, pin, patch, sdk, issue: async () => ({ accessKeyId: 'a', secretAccessKey: 'b', sessionToken: 'c' }) }));
    assert.equal(options.endpoint, endpoint);
    assert.equal(options.followRegionRedirects, false);
    assert.equal(options.maxAttempts, 1);
  });
}

test('caller endpoint is rejected before consuming the permit', async () => {
  let touched = false;
  await assert.rejects(scopedCapture({ auditOK: true, endpoint: 'http://example.invalid',
    patch: () => { touched = true; } }), /scoped capture failed/);
  assert.equal(touched, false);
});

test('loopback issuer uses the same fixed policy and rejects changes before fetch', async () => {
  const { issueLocal } = await import('./sts-local.mjs');
  const original = globalThis.fetch;
  const calls = [];
  globalThis.fetch = async (url, options) => {
    calls.push({ url, options });
    return { ok: true, text: async () => '<AccessKeyId>a</AccessKeyId><SecretAccessKey>b</SecretAccessKey><SessionToken>c</SessionToken>' };
  };
  try {
    await assert.rejects(issueLocal(root, now, { ...policy(now), Statement: [] }, AbortSignal.timeout(1000)));
    assert.equal(calls.length, 0);
    await issueLocal(root, now, policy(now), AbortSignal.timeout(1000));
    assert.equal(calls[0].url, 'http://127.0.0.1:19000');
    assert.equal(calls[0].options.redirect, 'error');
    assert.match(calls[0].options.headers.Authorization, /SignedHeaders=host;x-amz-content-sha256;x-amz-date/);
    assert.deepEqual(JSON.parse(new URLSearchParams(calls[0].options.body).get('Policy')), policy(now));
  } finally { globalThis.fetch = original; }
});

test('service audit refuses loopback, an incomplete audit and missing credentials before PATCH', async () => {
  const { sendServiceAudit } = await import('../../../scripts/incident/langfuse-audited.mjs');
  const { roleLink } = await import('../../../scripts/incident/langfuse-channel.mjs');
  const channel = prefix => ({ link: roleLink('capture','manager', {
    capture: prefix+'1', manager: prefix+'2', transfer: prefix+'3', store: prefix+'4', restore: prefix+'5',
  }) });
  let patches = 0;
  const options = { root, patch: () => { patches++; } };
  await assert.rejects(sendServiceAudit(channel('127.0.0.'), {}, false, options), /invalid audit binding/);
  await assert.rejects(sendServiceAudit(channel('192.178.1.'), {}, false, options), /audit failed/);
  await assert.rejects(sendServiceAudit(channel('192.178.1.'), {}, false, {}), /invalid audit binding/);
  assert.equal(patches, 0);
});
