// The trusted audit process supplies the issuer and SDK in-process.
// No endpoint overrides, credentials from the environment or production entrypoint.
import { consumeOnce } from './langfuse-once.mjs';
import { captureEvents } from './langfuse-events.mjs';
import { abortMs, readMs } from '../../argoproj/langfuse/files/langfuse-limits.mjs';

export function policy(now) {
  const date = { DateLessThan: { 'aws:CurrentTime': new Date(now + readMs).toISOString().replace(/\.\d{3}Z$/, 'Z') } };
  const arn = 'arn:aws:s3:::langfuse';
  return { Version: '2012-10-17', Statement: [
    { Effect: 'Allow', Action: ['s3:ListBucket'], Resource: [arn],
      Condition: { ...date, StringEquals: { 's3:prefix': ['events/'] } } },
    { Effect: 'Allow', Action: ['s3:GetObject'], Resource: [arn + '/events/*'], Condition: date },
  ] };
}

export function scopedCapture(options) {
  return capture(options, 'http://10.100.21.89:9000');
}

// Synthetic loopback rehearsals use a separate, explicitly selected path.
export function scopedCaptureLocal(options) {
  return capture(options, 'http://127.0.0.1:19000');
}

async function capture({ auditOK, audited, pin, patch, issue, sdk, ...extra }, endpoint) {
  let data;
  try {
    if (auditOK !== true || Object.hasOwn(extra, 'endpoint')) throw Error();
    await consumeOnce(pin, patch, 'capture');
    const now = Date.now();
    const signal = AbortSignal.timeout(abortMs);
    const credentials = await issue(now, policy(now), signal);
    if (!['accessKeyId', 'secretAccessKey', 'sessionToken'].every(k =>
      typeof credentials?.[k] === 'string' && credentials[k].trim().length)) throw Error();
    const client = new sdk.S3Client({
      endpoint, region: 'us-east-1', credentials,
      forcePathStyle: true, followRegionRedirects: false, maxAttempts: 1,
    });
    try {
      const send = command => {
        signal.throwIfAborted();
        return client.send(command, { abortSignal: signal });
      };
      data = await captureEvents({
        list: input => send(new sdk.ListObjectsV2Command({ ...input, MaxKeys: 50 })),
        get: input => send(new sdk.GetObjectCommand(input)),
      }, audited);
      signal.throwIfAborted();
      if (Date.now() >= now + abortMs) throw Error();
      return data;
    } finally { client.destroy(); }
  } catch {
    data?.fill(0);
    throw Error('scoped capture failed');
  }
}
