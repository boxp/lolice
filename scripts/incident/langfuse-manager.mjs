import { createHash } from 'node:crypto';
import { mkdirSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { saveRestic, readRestic } from './langfuse-restic.mjs';
import { packRepository, unpackRepository } from './langfuse-bundle.mjs';

function acknowledged(reply) {
  if (!Buffer.isBuffer(reply) || !reply.equals(Buffer.of(1))) throw new Error('missing acknowledgement');
}

// The caller provides an exclusive disposable parent and authenticated peers.
// A nonempty transfer writes once. An empty transfer reads that same object.
export async function manageTransfer(input, { binary, passwordFile, parent, transfer, restore }) {
  const work = join(parent, 'manager-work');
  const options = { binary, passwordFile, repository: join(work, 'repository') };
  let receipt, digest;
  try {
    mkdirSync(work, { mode: 0o700 });
    try {
      receipt = saveRestic(input, options);
      const bundle = packRepository(options.repository);
      digest = createHash('sha256').update(bundle).digest('hex');
      acknowledged(await transfer(bundle));
    } finally {
      rmSync(work, { recursive: true });
    }
  } finally {
    input.fill(0);
  }
  const received = await transfer(Buffer.alloc(0));
  mkdirSync(work, { mode: 0o700 });
  try {
    unpackRepository(received, digest, options.repository);
    const verified = readRestic({ ...options, ...receipt });
    try { acknowledged(await restore(verified)); }
    finally { verified.fill(0); }
  } finally {
    rmSync(work, { recursive: true });
  }
}
