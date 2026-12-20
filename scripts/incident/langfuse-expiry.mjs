// Isolated single-bucket observations only. Never print object identifiers.
import { isDeepStrictEqual } from 'node:util';
import { maxObjects } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

const day = 86400000;
function check(ok) {
  if (!ok) throw Error('isolated expiry mismatch');
}

function index(page) {
  check(page?.IsTruncated === false && page.NextContinuationToken === undefined &&
    Array.isArray(page.Contents) && page.KeyCount === page.Contents.length);
  const rows = new Map();
  for (const { Key, ETag, Size, LastModified } of page.Contents) {
    const modified = LastModified?.getTime();
    check(!rows.has(Key) && typeof ETag === 'string' && ETag.length > 0 &&
      Number.isSafeInteger(Size) && Size >= 0 && Number.isSafeInteger(modified) && modified >= 0);
    rows.set(Key, { ETag, Size, modified });
  }
  return rows;
}

// Call immediately after full content comparison. Use target PUT times,
// never the archived source timestamps, for the target's lifecycle.
export async function expiryBaseline(page, expected, head) {
  try {
    const rows = index(page);
    check(expected instanceof Set && expected.size > 0 && expected.size <= maxObjects &&
      rows.size === expected.size + 1 && rows.has('control'));
    let deadline;
    for (const [Key, { ETag, modified }] of rows) {
      check(Key === 'control' || (Key.startsWith('events/') && expected.has(Key)));
      const response = await head({ Bucket: 'langfuse', Key, IfMatch: ETag });
      if (Key === 'control') {
        check(response.Expiration === undefined);
        continue;
      }
      const expires = (Math.floor(modified / day) + 2) * day;
      check(deadline === undefined || deadline === expires);
      deadline = expires;
      check(response.Expiration === 'expiry-date="' + new Date(expires).toUTCString() + '", rule-id="expire-events"');
    }
    return { rows, deadline };
  } catch {
    throw Error('isolated expiry mismatch');
  }
}

export function compareExpiry({ rows, deadline }, page, observedAt) {
  try {
    check(Number.isSafeInteger(observedAt) && Number.isSafeInteger(deadline) &&
      [...rows.values()].every(row => row.modified <= observedAt));
    const expected = observedAt < deadline ? rows : new Map([['control', rows.get('control')]]);
    check(isDeepStrictEqual(index(page), expected));
  } catch {
    throw Error('isolated expiry mismatch');
  }
}

const minute = 60000;
const hour = 60 * minute;

// Input is a single uninterrupted scrape series from the restarted process.
export function scanHistory(samples) {
  check(Array.isArray(samples) && samples.length >= 2);
  const first = samples[0];
  let previous;
  const active = new Set();
  for (const sample of samples) {
    const { elapsed, finished, objects } = sample;
    check([elapsed, finished, objects].every(v => Number.isSafeInteger(v) && v >= 0));
    if (previous) {
      check(elapsed > previous.elapsed && elapsed - previous.elapsed <= 90000 &&
        finished >= previous.finished && objects >= previous.objects);
      const window = Math.floor((previous.elapsed - first.elapsed) / (10 * minute));
      if (finished > previous.finished && elapsed - first.elapsed <= (window + 1) * 10 * minute)
        active.add(window);
    }
    previous = sample;
  }
  const span = previous.elapsed - first.elapsed;
  check(span >= hour && previous.objects > first.objects);
  for (let i = 0; i < Math.floor(span / (10 * minute)); i++) check(active.has(i));
}

export function observationEnd(acquired, deadline) {
  check(Number.isSafeInteger(acquired) && acquired >= 0 && Number.isSafeInteger(deadline) &&
    deadline % day === 0 && deadline > acquired && deadline - acquired < 47 * hour);
  return Math.min(acquired + 47 * hour, deadline + hour);
}

// Synthetic isolated rehearsal only. Enter during the final minute before expiry.
// The caller owns process termination and disposal independently of this check.
export async function observeExpiry(initial, { acquired, list, verifyControl, now = Date.now,
  monotonic = () => performance.now(), wait = ms => new Promise(resolve => setTimeout(resolve, ms)) }) {
  const { rows, deadline } = initial;
  const stop = observationEnd(acquired, deadline);
  const start = now(), origin = monotonic();
  check(start >= deadline - minute && start < deadline && rows.has('control') &&
    rows.size > 1 && [...rows.values()].every(row => row.modified >= acquired));
  let last = start, tick = origin;
  function time() {
    const at = now(), current = monotonic();
    check(Number.isSafeInteger(at) && at >= last && at < stop && current >= tick &&
      Math.abs((at - start) - (current - origin)) < 1000);
    last = at;
    tick = current;
    return at;
  }
  let timer;
  const limit = new Promise((_, reject) => {
    timer = setTimeout(() => reject(Error('isolated expiry mismatch')), stop - start);
  });
  const bounded = operation => Promise.race([operation(), limit]);
  try {
    const before = await bounded(list);
    compareExpiry(initial, before, time());
    check(last < deadline);
    let remaining = rows;
    while (true) {
      const pause = Math.min(last < deadline ? deadline - last : minute, stop - last);
      const due = last + pause;
      while (last < due) {
        const prior = last;
        await bounded(() => wait(due - last));
        check(time() > prior);
      }
      check(last >= deadline);
      const page = await bounded(list);
      time();
      const next = index(page);
      check(next.has('control'));
      for (const [key, row] of next) check(isDeepStrictEqual(row, remaining.get(key)));
      if (next.size === 1) {
        compareExpiry(initial, page, last);
        check(await bounded(verifyControl) === true);
        time();
        return;
      }
      remaining = next;
    }
  } catch {
    throw Error('isolated expiry mismatch');
  } finally {
    clearTimeout(timer);
  }
}

// read() is a timeout-bounded scrape of the isolated server only.
export async function monitorScans(read, clock = () => performance.now(),
  wait = ms => new Promise(resolve => setTimeout(resolve, ms))) {
  const samples = [];
  while (true) {
    const { finished, objects } = await read();
    const elapsed = Math.floor(clock());
    const previous = samples.at(-1);
    check(Number.isSafeInteger(elapsed) && (!previous ||
      (elapsed > previous.elapsed && elapsed - previous.elapsed <= 90000 &&
        finished >= previous.finished && objects >= previous.objects)));
    samples.push({ elapsed, finished, objects });
    if (elapsed - samples[0].elapsed >= hour) return scanHistory(samples);
    await wait(minute);
  }
}

// Check before spending the capture permit. Recheck actual PUT times at restore.
export function restoreWindow(acquired, maxRestoreMs) {
  check(Number.isSafeInteger(acquired) && acquired >= 0 &&
    Number.isSafeInteger(maxRestoreMs) && maxRestoreMs > 0);
  const midnight = (Math.floor(acquired / day) + 1) * day;
  check(acquired + maxRestoreMs < midnight);
  observationEnd(acquired, midnight + day);
  return midnight + day;
}
