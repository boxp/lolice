// Closed rehearsal only. Supply this client to the audit step alone. Observe
// the existing stream without issuing another request or retaining the body.
import { auditIndex, auditRow } from './langfuse-events.mjs';
import { maxObjects } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

export function witnessAudit(sdk) {
  const listed = new Map(), requested = new Set(), rows = [], tokens = new Set();
  let next, complete = false, failed = false;
  const invalid = () => { failed = true; return Error('audit evidence unavailable'); };
  class S3Client extends sdk.S3Client {
    async send(command, options) {
      try {
        const input = command.input;
        if (failed || input.Bucket !== 'langfuse') throw invalid();
        if (command instanceof sdk.GetObjectCommand) {
          const item = listed.get(input.Key);
          if (!complete || !item || requested.has(input.Key)) throw invalid();
          requested.add(input.Key);
          const response = await super.send(command, options);
          const body = response.Body;
          let row;
          try { row = auditRow(item, response); }
          catch { body.destroy?.(); throw invalid(); }
          async function* chunks() {
            try {
              for await (const chunk of body) {
                row.update(chunk);
                yield chunk;
              }
              rows.push(row.finish());
            } catch { throw invalid(); }
          }
          return { ...response, Body: { destroy: () => body.destroy?.(), [Symbol.asyncIterator]: chunks } };
        }
        if (!(command instanceof sdk.ListObjectsV2Command) || complete ||
            input.Prefix !== 'events/' || input.ContinuationToken !== next) throw invalid();
        const page = await super.send(command, options);
        if (!Array.isArray(page.Contents) || !page.Contents.length ||
            typeof page.IsTruncated !== 'boolean') throw invalid();
        for (const item of page.Contents) {
          if (listed.size >= maxObjects || listed.has(item.Key)) throw invalid();
          listed.set(item.Key, item);
        }
        next = page.NextContinuationToken;
        complete = !page.IsTruncated;
        if (complete ? next != null : typeof next !== 'string' || !next || tokens.has(next)) throw invalid();
        if (!complete) tokens.add(next);
        return page;
      } catch { throw invalid(); }
    }
  }
  return { S3Client, rows() {
    if (!complete || failed) throw invalid();
    auditIndex(rows, listed.size);
    return rows;
  } };
}
