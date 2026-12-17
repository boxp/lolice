// Isolated single-bucket observations only. Never print object identifiers.
import { isDeepStrictEqual } from 'node:util';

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
    check(expected instanceof Set && expected.size > 0 && expected.size <= 200 &&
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
