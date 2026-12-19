import { decodeEvents } from './langfuse-events.mjs';
import { createHash } from 'node:crypto';

// captureEvents bounds the header and bodies independently.
const maxArchive = 4 + 1024 ** 2 + 32 * 1024 ** 2;

// Own and erase every consumed input chunk and the assembled archive.
// Supply expectedDigest from a trusted source to verify the header as well.
export async function withArchive(input, length, restore, expectedDigest) {
  let archive;
  try {
    if (!Number.isSafeInteger(length) || length < 4 || length > maxArchive)
      throw Error('invalid archive length');
    archive = Buffer.alloc(length);
    let offset = 0;
    for await (const chunk of input) {
      try {
        if (!(chunk instanceof Uint8Array) || chunk.length > length - offset)
          throw Error('invalid archive length');
        archive.set(chunk, offset);
        offset += chunk.length;
      } finally {
        if (chunk instanceof Uint8Array) chunk.fill(0);
      }
    }
    if (offset !== length) throw Error('invalid archive length');
    if (typeof expectedDigest !== 'string' || !/^[a-f0-9]{64}$/.test(expectedDigest) ||
         createHash('sha256').update(archive).digest('hex') !== expectedDigest)
      throw Error('invalid archive digest');
    decodeEvents(archive);
    return await restore(archive);
  } finally {
    archive?.fill(0);
  }
}
