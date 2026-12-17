// BOXP-1283 #1947 signing fixture, limited to synthetic loopback MinIO.
import { createHash, createHmac } from 'node:crypto';
const endpoint = 'http://127.0.0.1:19000';
export async function issueLocal(root, now, policy, signal) {
  const body = new URLSearchParams({
    Action: 'AssumeRole', Version: '2011-06-15', DurationSeconds: '900',
    RoleArn: 'arn:aws:iam::123456789012:role/BOXP1285', RoleSessionName: 'BOXP1285',
    Policy: JSON.stringify(policy),
  }).toString();
  const time = new Date(now).toISOString().replace(/[:-]|\.\d{3}/g, '');
  const parts = [time.slice(0, 8), 'us-east-1', 'sts', 'aws4_request'];
  const scope = parts.join('/');
  const hash = data => createHash('sha256').update(data).digest('hex');
  const mac = (key, data) => createHmac('sha256', key).update(data).digest();
  const signed = 'host;x-amz-content-sha256;x-amz-date';
  const headers = ['host:' + new URL(endpoint).host, 'x-amz-content-sha256:' + hash(body), 'x-amz-date:' + time];
  const canonical = ['POST', '/', '', ...headers, '', signed, hash(body)].join('\n');
  const key = parts.reduce(mac, 'AWS4' + root.secretAccessKey);
  const signature = mac(key, ['AWS4-HMAC-SHA256', time, scope, hash(canonical)].join('\n')).toString('hex');
  const res = await fetch(endpoint, { method: 'POST', redirect: 'error', signal, body, headers: {
    'Content-Type': 'application/x-www-form-urlencoded', 'X-Amz-Date': time, 'X-Amz-Content-Sha256': hash(body),
    Authorization: 'AWS4-HMAC-SHA256 Credential=' + root.accessKeyId + '/' + scope + ', SignedHeaders=' + signed + ', Signature=' + signature,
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
