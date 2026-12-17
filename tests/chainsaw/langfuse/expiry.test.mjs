import test from 'node:test';
import assert from 'node:assert/strict';
import { expiryBaseline, compareExpiry } from '../../../scripts/incident/langfuse-expiry.mjs';

const start = Date.parse('2026-12-17T22:00Z');
const end = Date.parse('2026-12-19T00:00Z');
const item = Key => ({ Key, Size: 1, ETag: '"abc"', LastModified: new Date(start) });
const a = item('events/a'), b = item('events/b'), control = item('control');
const page = (...Contents) => ({ IsTruncated: false, Contents, KeyCount: Contents.length });
const expected = new Set([a.Key, b.Key]);
const expiry = 'expiry-date="Sat, 19 Dec 2026 00:00:00 GMT", rule-id="expire-events"';
const head = async ({ Key }) => Key === 'control' ? {} : { Expiration: expiry };
const baseline = (p, read = head) => expiryBaseline(p, expected, read);

test('UTC midnight following a full day, only control remains', async () => {
  const initial = await baseline(page(control, a, b));
  assert.equal(initial.deadline, end);
  compareExpiry(initial, page(a, control, b), end - 1);
  compareExpiry(initial, page(control), end);
  for (const [p, at] of [[page(control), end - 1], [page(a, control), end],
    [page(), end], [page(control, control), end], [page(control, item('extra')), end],
    [page({ ...control, ETag: '"new"' }), end], [{ ...page(control), IsTruncated: true }, end],
    [page(control), NaN], [page(control, a, a), end - 1]])
    assert.throws(() => compareExpiry(initial, p, at), /^Error: isolated expiry mismatch$/);
});

test('incomplete or inconsistent baseline and HEAD evidence fail closed', async () => {
  for (const p of [page(a, b), page(a, a, control), page(a, control, b, item('extra')),
    { ...page(a, b, control), NextContinuationToken: 'more' },
    page(a, { ...b, LastModified: new Date(start + 86400000) }, control)])
    await assert.rejects(baseline(p));
  for (const read of [async () => ({}), async () => ({ Expiration: expiry }),
    async () => ({ Expiration: expiry.replace('19', '18') }), async () => { throw Error('private'); }])
    await assert.rejects(baseline(page(a, b, control), read), /^Error: isolated expiry mismatch$/);
});
