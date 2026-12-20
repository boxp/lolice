import { readFileSync } from 'node:fs';
import { maxSealed as maxLength } from '../../argoproj/langfuse/files/langfuse-limits.mjs';
import { createCipheriv, createDecipheriv, randomBytes, scryptSync } from 'node:crypto';

const magic = Buffer.from('LFSEAL01', 'ascii');
const headerLength = 52;
const tagLength = 16;

function withKey(path, salt, operation) {
  let password;
  let key;
  try {
    password = readFileSync(path);
    let length = password.length;
    if (length && password[length - 1] === 10) {
      length--;
      if (length && password[length - 1] === 13) length--;
    }
    if (!length || password.subarray(0, length).some(byte => byte === 10 || byte === 13)) {
      throw new Error();
    }
    key = scryptSync(password.subarray(0, length), salt, 32, {
      N: 65536, r: 8, p: 1, maxmem: 128 * 1024 * 1024,
    });
    return operation(key);
  } finally {
    password?.fill(0);
    key?.fill(0);
  }
}

export function seal(bundleBuffer, passwordFilePath) {
  try {
    if (!Buffer.isBuffer(bundleBuffer) || bundleBuffer.length > maxLength - headerLength - tagLength) throw new Error();
    const header = Buffer.concat([magic, randomBytes(32), randomBytes(12)]);
    return withKey(passwordFilePath, header.subarray(8, 40), key => {
      const cipher = createCipheriv('aes-256-gcm', key, header.subarray(40));
      cipher.setAAD(header);
      return Buffer.concat([header, cipher.update(bundleBuffer), cipher.final(), cipher.getAuthTag()]);
    });
  } catch {
    throw new Error('Seal operation failed');
  }
}

export function unseal(cipherBuffer, passwordFilePath) {
  let plaintext;
  try {
    if (!Buffer.isBuffer(cipherBuffer) || cipherBuffer.length < headerLength + tagLength ||
        cipherBuffer.length > maxLength || !cipherBuffer.subarray(0, 8).equals(magic)) throw new Error();
    const header = cipherBuffer.subarray(0, headerLength);
    return withKey(passwordFilePath, header.subarray(8, 40), key => {
      const cipher = createDecipheriv('aes-256-gcm', key, header.subarray(40));
      cipher.setAAD(header);
      cipher.setAuthTag(cipherBuffer.subarray(-tagLength));
      plaintext = cipher.update(cipherBuffer.subarray(headerLength, -tagLength));
      const final = cipher.final();
      const result = Buffer.concat([plaintext, final]);
      final.fill(0);
      return result;
    });
  } catch {
    throw new Error('Seal operation failed');
  } finally {
    plaintext?.fill(0);
  }
}
