// BOXP-1283 offline rehearsal. No I/O. Only archive may go to storage.
// The caller must authenticate both pins independently and bound memory before reading.
import {
  createCipheriv, createDecipheriv, createHash, privateDecrypt, publicEncrypt, randomBytes,
} from 'node:crypto';

const magic = Buffer.from('LF1283v1');
const ivSize = 12, tagSize = 16;
const oaep = key => ({ key, oaepHash: 'sha256' });

export function checkSize(bytes) {
  if (!Number.isSafeInteger(bytes) || bytes <= 0 || bytes > 50 * 1024 ** 3)
    throw new Error('invalid archive size');
}

function verify({ publicKey, pin }) {
  if (publicKey.type !== 'public' || publicKey.asymmetricKeyType !== 'rsa' ||
      publicKey.asymmetricKeyDetails.modulusLength < 3072)
    throw new Error('invalid recipient');
  const der = publicKey.export({ format: 'der', type: 'spki' });
  if (createHash('sha256').update(der).digest('hex') !== pin)
    throw new Error('recipient mismatch');
}

export function seal(payload, owner, lab) {
  verify(owner);
  verify(lab);
  if (owner.pin === lab.pin) throw new Error('distinct recipients required');
  if (!Buffer.isBuffer(payload) || !payload.length) throw new Error('empty input');
  const key = randomBytes(32);
  try {
    const wrapped = publicEncrypt(oaep(owner.publicKey), key);
    const length = Buffer.alloc(2);
    length.writeUInt16BE(wrapped.length);
    const iv = randomBytes(ivSize);
    const header = Buffer.concat([magic, length, wrapped, iv]);
    checkSize(header.length + payload.length + tagSize);
    const cipher = createCipheriv('aes-256-gcm', key, iv);
    cipher.setAAD(header);
    const archive = Buffer.concat([header, cipher.update(payload), cipher.final(), cipher.getAuthTag()]);
    return { archive, labWrap: publicEncrypt(oaep(lab.publicKey), key) };
  } finally {
    key.fill(0);
  }
}

// labWrap is supplied separately in RAM. Only the synthetic owner test uses the embedded wrap.
export function openEnvelope(archive, privateKey, labWrap) {
  checkSize(archive.length);
  const start = magic.length + 2;
  const end = start + archive.readUInt16BE(magic.length);
  const body = end + ivSize;
  if (!archive.subarray(0, magic.length).equals(magic) || end - start < 384 ||
      body + tagSize >= archive.length) throw new Error('invalid envelope');
  const key = privateDecrypt(oaep(privateKey), labWrap ?? archive.subarray(start, end));
  let clear;
  try {
    const decipher = createDecipheriv('aes-256-gcm', key, archive.subarray(end, body));
    decipher.setAAD(archive.subarray(0, body));
    decipher.setAuthTag(archive.subarray(-tagSize));
    clear = decipher.update(archive.subarray(body, -tagSize));
    decipher.final();
    return clear;
  } catch (error) {
    clear?.fill(0);
    throw error;
  } finally {
    key.fill(0);
  }
}
