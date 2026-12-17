import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash, generateKeyPairSync, randomBytes } from 'node:crypto';
import { seal, openEnvelope, checkSize } from '../../../scripts/incident/langfuse-envelope.mjs';

const hash = bytes => createHash('sha256').update(bytes).digest('hex');
function fixture(modulusLength = 3072) {
  const { publicKey, privateKey } = generateKeyPairSync('rsa', { modulusLength });
  const pin = hash(publicKey.export({ format: 'der', type: 'spki' }));
  return { recipient: { publicKey, pin }, privateKey };
}
const owner = fixture(), lab = fixture();
const pack = data => seal(data, owner.recipient, lab.recipient);

test('128 synthetic records survive owner-only storage and isolated recovery', () => {
  const record = 256 * 1024, chunk = 8 * 1024 ** 2;
  const input = randomBytes(128 * record);
  const { archive, labWrap } = pack(input);
  assert.equal(archive.length, input.length + 8 + 2 + 384 + 12 + 16);
  assert.equal(archive.includes(labWrap), false);
  const digest = hash(archive);
  const parts = [];
  for (let i = 0; i < archive.length; i += chunk)
    parts.push(Buffer.from(archive.subarray(i, i + chunk)));
  assert.equal(parts.length, 5);
  const received = Buffer.concat(parts);
  assert.equal(hash(received), digest);
  const restored = openEnvelope(received, lab.privateKey, labWrap);
  assert.equal(restored.length, input.length);
  for (let i = 0; i < input.length; i += record)
    assert.equal(hash(restored.subarray(i, i + record)), hash(input.subarray(i, i + record)));
  assert.equal(hash(openEnvelope(received, owner.privateKey)), hash(input));
});

test('reject missing, mismatched, private, weak or reused recipients', () => {
  const data = Buffer.of(1);
  for (const bad of [undefined, { ...owner.recipient, pin: lab.recipient.pin },
    { ...owner.recipient, publicKey: owner.privateKey }, fixture(2048).recipient]) {
    assert.throws(() => seal(data, bad, lab.recipient));
    assert.throws(() => seal(data, owner.recipient, bad));
  }
  assert.throws(() => seal(data, owner.recipient, owner.recipient));
});

test('reject wrong key, swapped recovery wrap, edited header/body/tag and truncation', () => {
  const { archive, labWrap } = pack(Buffer.of(1, 2, 3));
  assert.throws(() => openEnvelope(archive, lab.privateKey));
  assert.throws(() => openEnvelope(archive, lab.privateKey, pack(Buffer.of(1)).labWrap));
  for (const i of [0, 9, 10, 394, 406, archive.length - 1]) {
    const changed = Buffer.from(archive);
    changed[i] ^= 1;
    assert.throws(() => openEnvelope(changed, lab.privateKey, labWrap));
  }
  assert.throws(() => openEnvelope(archive.subarray(0, -1), lab.privateKey, labWrap));
});

test('limit includes header and tag', () => {
  const max = 50 * 1024 ** 3;
  checkSize(max);
  for (const n of [0, NaN, max + 1]) assert.throws(() => checkSize(n));
});
