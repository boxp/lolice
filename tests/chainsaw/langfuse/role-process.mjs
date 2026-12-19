// Only launched by publisher-api in a private network. No API credentials.
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { networkInterfaces } from 'node:os';
import { randomBytes } from 'node:crypto';
import { resolve } from 'node:path';
import { existsSync, unlinkSync, writeFileSync } from 'node:fs';
import { awaitDownstream, runRole } from '../../../scripts/incident/langfuse-startup.mjs';
import { exchangeWhenReady, listenChannel, roleLink } from '../../../scripts/incident/langfuse-channel.mjs';
import { captureEvents, decodeEvents } from '../../../scripts/incident/langfuse-events.mjs';
import { listenTransfer, listenRestore } from '../../../scripts/incident/langfuse-roles.mjs';
import { listenManager } from '../../../scripts/incident/langfuse-manager-server.mjs';
import { consumeOnce } from '../../../scripts/incident/langfuse-once.mjs';
import { localPatch } from '../../../scripts/incident/langfuse-local.mjs';

assert.deepEqual(Object.keys(networkInterfaces()).sort(), ['lo','lo:1','lo:2','lo:3','lo:4','lo:5']);
const role = process.argv[2];
const deadline = performance.now() + 25000;
const receive = async expected => assert.deepEqual(await once(process,'message'), [expected, undefined]);
const rows = Array.from({ length: 127 }, (_, i) => ({ Key: 'events/'+i, Size: 4096,
  ETag: '"synthetic"', LastModified: new Date(1000) }));
const body = i => Buffer.alloc(4096,i);
const attrs = { ContentType: 'application/octet-stream', Metadata: {} };
let key;
await runRole({ role, env: process.env, deadline,
  directory: role === 'capture' ? '.' : 'manager-volume',
  async publish(line) {
    process.send(line);
  },
  async run({ peer, ips }) {
    const opts = { ips, timeoutMs: 15000, peer(name) {
      const tls = peer(name);
      key = tls.key;
      return tls;
    } };
    await awaitDownstream(role, opts, deadline);
    if (role === 'capture') {
      const link = roleLink(role, 'manager', ips);
      const reply = await exchangeWhenReady({ ...opts.peer('manager'), link,
        timeoutMs: opts.timeoutMs, maxRequest: 34 * 1024 ** 2, maxResponse: 1 }, link.port, async () => {
        await consumeOnce(JSON.parse(process.argv[3]), localPatch({ path: 'permit.sock', deadline }), 'capture');
        return captureEvents({
          list: async () => ({ Contents: rows, IsTruncated: false }),
          async get({ Key }) {
            const i = rows.findIndex(row => row.Key === Key);
            return { ...rows[i], ...attrs, ContentLength: 4096, Body: [body(i)] };
          },
        });
      });
      assert.deepEqual(reply, Buffer.of(1));
      return;
    }
    const passwordFile = resolve('synthetic-password');
    let server, saved, calls = 0;
    const stop = receive('stop');
    try {
      if (role === 'manager') {
        writeFileSync(passwordFile, randomBytes(32).toString('hex'), { flag: 'wx', mode: 0o600 });
        server = await listenManager({ ...opts, binary: process.env.RESTIC_TEST_BINARY,
          parent: process.cwd(), passwordFile });
      } else if (role === 'transfer') {
        server = await listenTransfer(opts);
      } else if (role === 'restore') {
        server = await listenRestore({ ...opts, restore(bytes) {
          assert.equal(++calls, 1);
          const events = decodeEvents(bytes);
          assert.equal(events.length, rows.length);
          events.forEach((event,i) => assert.deepEqual(event, { Key: rows[i].Key, ...attrs, Body: body(i) }));
        } });
      } else {
        assert.equal(role, 'store');
        server = await listenChannel({ ...opts.peer('transfer'), link: roleLink('transfer',role,ips),
          timeoutMs: opts.timeoutMs, maxRequest: 64 * 1024 ** 2, maxResponse: 64 * 1024 ** 2 }, async data => {
          if (++calls === 1) {
            assert.equal(data.subarray(0,8).toString(), 'LFSEAL01');
            saved = data;
            return Buffer.of(1);
          }
          assert.equal(calls, 2);
          assert.equal(data.length, 0);
          return saved;
        });
      }
      await stop;
      assert.equal(server.closed, false);
      if (role === 'manager') {
        await server.completed;
        assert.equal(existsSync('manager-work'), false);
      }
      if (role === 'restore') assert.equal(calls, 1);
      if (role === 'store') assert.equal(calls, 2);
    } finally {
      await server?.close();
      saved?.fill(0);
      if (role === 'manager') unlinkSync(passwordFile);
    }
  },
});
assert.ok(key?.length && key.every(b => b === 0));
process.disconnect();
