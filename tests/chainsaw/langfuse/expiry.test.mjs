import test from 'node:test';
import assert from 'node:assert/strict';
import { expiryBaseline, compareExpiry, scanHistory, observationEnd, observeExpiry, monitorScans } from '../../../scripts/incident/langfuse-expiry.mjs';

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


const minute = 60000;
const hour = 60 * minute;
const history = Array.from({ length: 61 }, (_, i) => ({
  elapsed: i * minute, finished: i, objects: i > 0 ? 1 : 0,
}));

test('one hour of scanner evidence requires progress, coverage and no gaps', () => {
  scanHistory(history);
  for (const bad of [history.slice(1), history.filter((_, i) => i !== 25),
    history.with(30, history[29]), history.with(25, { ...history[25], objects: 0 }),
    history.map(s => ({ ...s, objects: 0 })),
    history.map(s => ({ ...s, finished: Math.min(49, s.finished) }))])
    assert.throws(() => scanHistory(bad));
});

test('budget starts at capture and reserves disposal time', () => {
  assert.equal(observationEnd(start, end), end + hour);
  assert.equal(observationEnd(end - 46.5 * hour, end), end + hour / 2);
  for (const at of [end - 48 * hour, end - 47 * hour, NaN, end, -1])
    assert.throws(() => observationEnd(at, end));
});

async function exercise(pages, { acquired = start, drift = 0, delay = 0, match = true, early = false } = {}) {
  const initial = await baseline(page(a, b, control));
  let now = end - minute, calls = 0;
  await observeExpiry(initial, {
    acquired, now: () => now, monotonic: () => now + (calls ? drift : 0),
    wait: async ms => { assert.ok(ms > 0 && ms <= minute); now += ms - (early ? 1 : 0); early = false; },
    list: async () => {
      const response = pages[Math.min(calls++, pages.length - 1)];
      if (calls > 1) now += delay;
      return response;
    },
    verifyControl: async () => match,
  });
  return calls;
}

test('observe the pre-expiry list and wait for target disappearance only', async () => {
  const full = page(control, a, b), partial = page(control, b), done = page(control);
  assert.equal(await exercise([full, full, partial, done]), 4);
  assert.equal(await exercise([full, done], { early: true }), 2);
  for (const bad of [partial, page(a, b), page(control, item('events/c')),
    page(control, { ...b, Size: 2 }), { ...done, IsTruncated: true }]) {
    await assert.rejects(exercise([bad, done]));
    if (bad !== partial) await assert.rejects(exercise([full, bad, done]));
  }
  await assert.rejects(exercise([full, partial, full, done]));
  await assert.rejects(exercise([full, full]));
  for (const opts of [{ acquired: end - 48 * hour }, { delay: hour }, { match: false }, { drift: hour }])
    await assert.rejects(exercise([full, done], opts));
});


test('sample the restarted server for a full hour with bounded gaps', async () => {
  let clock = 0;
  const read = async () => ({ finished: clock / minute, objects: clock / minute });
  const run = gap => monitorScans(read, () => clock, async ms => { clock += ms + gap; });
  await run(0);
  assert.equal(clock, hour);
  await assert.rejects(run(minute));
  await assert.rejects(monitorScans(async () => { throw Error('lost'); }));
});

test('reserve time for restore and disposal before starting capture', async () => {
  const { restoreWindow } = await import('../../../scripts/incident/langfuse-expiry.mjs');
  const at = time => Date.parse('2026-12-17T' + time + 'Z');
  assert.equal(restoreWindow(at('02:00'), 900000), end);
  for (const time of ['00:17', '01:00', '23:45', '23:55'])
    assert.throws(() => restoreWindow(at(time), 900000));
  for (const duration of [0, -1, NaN, 86400000]) assert.throws(() => restoreWindow(start, duration));
});
