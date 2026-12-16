// BOXP-1283. No credential handoff, object bodies, retries or additional network rules.
import { createHash, createHmac } from 'node:crypto';
import { setTimeout as sleep } from 'node:timers/promises';

const endpoint = 'http://langfuse-minio:9000';
const start = Date.parse('2026-12-16T17:17:00Z');
export function eligible(host, now, override) {
  return !override && /^langfuse-retention-29957357-[a-z0-9]{5}$/.test(host)
    && start <= now && now < start + 120000;
}

export function policy(now) {
  const date = { DateLessThan: { 'aws:CurrentTime': new Date(now + 15000).toISOString().replace(/\.\d{3}Z$/, 'Z') } };
  const arn = 'arn:aws:s3:::langfuse';
  return { Version: '2012-10-17', Statement: [
    { Effect: 'Allow', Action: ['s3:ListBucket'], Resource: [arn],
      Condition: { ...date, StringEquals: { 's3:prefix': ['events/'] } } },
    { Effect: 'Allow', Action: ['s3:GetObject'], Resource: [arn + '/events/*'], Condition: date },
  ] };
}

// The worker provides client-s3, but client-sts is not a declared dependency.
// Sign exactly one fixed STS request. Never follow redirects or log the response.
async function issue(now, signal) {
  const body = new URLSearchParams({
    Action: 'AssumeRole', Version: '2011-06-15', DurationSeconds: '900',
    RoleArn: 'arn:aws:iam::123456789012:role/BOXP1283', RoleSessionName: 'BOXP1283',
    Policy: JSON.stringify(policy(now)),
  }).toString();
  const time = new Date(now).toISOString().replace(/[:-]|\.\d{3}/g, '');
  const parts = [time.slice(0, 8), 'us-east-1', 'sts', 'aws4_request'];
  const scope = parts.join('/');
  const hash = data => createHash('sha256').update(data).digest('hex');
  const mac = (key, data) => createHmac('sha256', key).update(data).digest();
  const signed = 'host;x-amz-content-sha256;x-amz-date';
  const headers = ['host:' + new URL(endpoint).host, 'x-amz-content-sha256:' + hash(body), 'x-amz-date:' + time];
  const canonical = ['POST', '/', '', ...headers, '', signed, hash(body)].join('\n');
  const key = parts.reduce(mac, 'AWS4' + process.env.MINIO_ROOT_PASSWORD);
  const signature = mac(key, ['AWS4-HMAC-SHA256', time, scope, hash(canonical)].join('\n')).toString('hex');
  const res = await fetch(endpoint, { method: 'POST', redirect: 'error', signal, body, headers: {
    'Content-Type': 'application/x-www-form-urlencoded', 'X-Amz-Date': time, 'X-Amz-Content-Sha256': hash(body),
    Authorization: 'AWS4-HMAC-SHA256 Credential=minio/' + scope + ', SignedHeaders=' + signed + ', Signature=' + signature,
  } });
  if (!res.ok) throw new Error('STS');
  const xml = await res.text();
  const read = tag => {
    const value = xml.match(new RegExp('<' + tag + '>([^<]+)</' + tag + '>'))?.[1];
    if (!value) throw new Error('missing field');
    return value;
  };
  return { accessKeyId: read('AccessKeyId'), secretAccessKey: read('SecretAccessKey'), sessionToken: read('SessionToken') };
}

export async function verify(send, wait) {
  const list = { Bucket: 'langfuse', Prefix: 'events/', MaxKeys: 1 };
  const key = (await send('list', list)).Contents?.[0]?.Key;
  if (!key?.startsWith('events/')) throw new Error('no sample');
  const head = { Bucket: list.Bucket, Key: key };
  await send('head', head);
  async function denied(op, args) {
    try { await send(op, args); }
    catch (e) {
      // HEAD responses have no XML error body.
      if (e.$metadata?.httpStatusCode === 403 && (op === 'head' || e.name === 'AccessDenied')) return;
      throw e;
    }
    throw new Error('unexpected access');
  }
  await denied('list', { ...list, Prefix: 'other/' });
  await wait();
  await denied('list', list);
  await denied('head', head);
}

export async function probe({ S3Client, ListObjectsV2Command, HeadObjectCommand }) {
  const now = Date.now();
  const signal = AbortSignal.timeout(25000);
  const credentials = await issue(now, signal);
  const client = new S3Client({ endpoint, region: 'us-east-1', credentials, forcePathStyle: true,
    followRegionRedirects: false, maxAttempts: 1 });
  try {
    await verify((op, args) => {
      const Command = op === 'list' ? ListObjectsV2Command : HeadObjectCommand;
      return client.send(new Command(args), { abortSignal: signal });
    }, () => {
      if (Date.now() >= now + 14000) throw new Error('prefix check too late');
      return sleep(now + 17000 - Date.now(), undefined, { signal });
    });
  } finally {
    client.destroy();
  }
}
