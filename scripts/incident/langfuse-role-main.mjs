// BOXP-1285. Entry point of one management Pod. Prints fixed text only.
import { createHash, randomBytes } from 'node:crypto';
import { existsSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { managementMs } from '../../argoproj/langfuse/files/langfuse-limits.mjs';
import { createPatch } from './langfuse-api.mjs';
import { placeFile } from './langfuse-capture.mjs';
import { roleLink } from './langfuse-channel.mjs';
import { inspectDrive, rehearsalBytes, rehearseDrive } from './langfuse-direct.mjs';
import { listenManager } from './langfuse-manager-server.mjs';
import { authorize } from './langfuse-oauth.mjs';
import { assertNoTCP } from './langfuse-quiescent.mjs';
import { listenReceiver } from './langfuse-receiver.mjs';
import { listenRestore, listenTransfer } from './langfuse-roles.mjs';
import { awaitDownstream, runRole } from './langfuse-startup.mjs';
import { dedicatedStore } from './langfuse-store.mjs';
import { supervise } from './langfuse-supervisor.mjs';

const { ROLE: role, MODE: mode, RUN_ROOT: root = '' } = process.env;
const work = root + '/work', timeoutMs = 480000, hour = 3600000;
const deadline = performance.now() + managementMs - 1000;
const service = mode === 'service';
let stage = 'start', archive, acquired, verified = role !== 'restore';

function say(next) {
  stage = next;
  console.log('boxp-1285 ' + role + ' ' + stage);
}

// The synthetic store keeps the sealed bytes in memory. No Drive projection exists.
function memoryStore() {
  return async bytes => {
    const saved = Buffer.from(bytes);
    return async () => saved;
  };
}

const storeStages = ['token', 'root', 'quota', 'start', 'session', 'chunk', 'complete', 'meta', 'readback', 'delete', 'gone', 'input'];
const storeStage = value => storeStages.includes(value) ? value : 'input';
// BOXP-1347: a session failure also names the fixed part of the Location that did not match.
const storePart = error => storeStage(error?.stage) === 'session' && ['form', 'origin', 'path', 'type', 'id', 'extra'].includes(error?.part) ? ' part=' + error.part : '';

function driveStore() {
  const pins = JSON.parse(process.env.DRIVE_PINS);
  const read = () => Object.fromEntries(['client_id', 'client_secret', 'token'].map(name =>
    [name, readFileSync(root + '/run/drive-auth/' + name, 'utf8').trim()]));
  return { inspect: async () => inspectDrive(await authorize(read(), undefined, pins)),
    // BOXP-1347: one synthetic write, check and delete of that file, before listening.
    async rehearse() {
      let request;
      try { request = await authorize(read(), undefined, pins); } catch (error) {
        throw Object.assign(Error('rehearsal rejected'), { stage: 'token',
          status: Number.isInteger(error?.status) ? error.status : 'none', created: false, deleted: false });
      }
      return rehearseDrive(rehearsalBytes(), request);
    },
    save: dedicatedStore(read, undefined, pins) };
}

async function listen(options, drive) {
  if (role === 'transfer') return listenTransfer(options);
  if (role === 'restore') return listenRestore({ ...options, restore(bytes) { archive = Buffer.from(bytes); } });
  if (role === 'manager') {
    const passwordFile = service ? root + '/run/restic/password' : work + '/synthetic-password';
    if (!service) writeFileSync(passwordFile, randomBytes(32).toString('hex'), { flag: 'wx', mode: 0o600 });
    return listenManager({ ...options, binary: root + '/tools/restic', parent: work, passwordFile });
  }
  // Reviewed after this Pod was created, so it arrives as a separate projection.
  const pin = JSON.parse(readFileSync(root + '/run/store-pin/pin', 'utf8'));
  if (drive) { await drive.inspect(); say('drive reinspected'); }
  const save = drive?.save ?? memoryStore();
  const patch = input => createPatch({ role: 'store', serviceIP: '10.96.0.1',
    ca: readFileSync(root + '/run/api/ca.crt'), token: readFileSync(root + '/run/api/token', 'utf8').trim() })(input);
  return listenReceiver({ ...options.peer('transfer'), link: roleLink('transfer', 'store', options.ips), timeoutMs },
    { pin, patch }, async bytes => {
      say('permit spent');
      let fetch;
      try { fetch = await save(bytes); } catch (error) {
        // Fixed stage names and an HTTP status number only (BOXP-1347).
        console.log('boxp-1285 store failed at=' + storeStage(error?.stage) + ' status=' +
          (Number.isInteger(error?.status) ? error.status : 'none') + storePart(error));
        throw error;
      }
      console.log('boxp-1285 store sealed bytes=' + bytes.length + ' sha256=' +
        createHash('sha256').update(bytes).digest('hex'));
      return async () => {
        say('read back');
        try { return await fetch(); } catch (error) {
          console.log('boxp-1285 store failed at=' + storeStage(error?.stage) + ' status=' +
            (Number.isInteger(error?.status) ? error.status : 'none') + storePart(error));
          throw error;
        }
      };
    });
}

async function restoreArchive() {
  // Listener sockets may need up to a minute to leave the closing states.
  for (let i = 0; ; i++) {
    try { assertNoTCP(); break; } catch (error) { if (i === 90) throw error; }
    await sleep(1000);
  }
  say('isolated');
  const digest = createHash('sha256').update(archive).digest('hex');
  const remaining = acquired + 47 * hour - Date.now();
  if (remaining <= 0) return false;
  const entry = fileURLToPath(new URL('./langfuse-restore-pod.mjs', import.meta.url));
  return supervise(work, entry, service ? remaining : Math.min(remaining, hour / 4), { data: archive,
    args: [root + '/tools/minio', process.env.SDK_ROOT ?? '/app/worker/', service ? 'long' : 'short',
      String(acquired), String(archive.length), digest] });
}

try {
  if (!['manager', 'transfer', 'store', 'restore'].includes(role) || !['synthetic', 'service'].includes(mode) ||
      readdirSync(work).length) throw Error();
  const drive = role === 'store' && service ? driveStore() : undefined;
  if (drive) { await drive.inspect(); say('drive inspected'); }
  // Only before the store's pin is projected, so a Pod made for the capture never rehearses.
  if (drive && !existsSync(root + '/run/store-pin/pin')) {
    try { await drive.rehearse(); } catch (error) {
      const status = Number.isInteger(error?.status) ? error.status : 'none';
      const deleted = [true, false, 'unknown'].includes(error?.deleted) ? error.deleted : 'unknown';
      console.log('boxp-1285 store rehearsal failed at=' + storeStage(error?.stage) + ' status=' + status +
        ' created=' + ([true, 'unknown'].includes(error?.created) ? error.created : false) + ' deleted=' + deleted + storePart(error));
      throw error;
    }
    console.log('boxp-1285 store drive rehearsed bytes=4096');
  }
  await runRole({ role, env: process.env, deadline, directory: root + '/run/boxp-1285',
    publish(line) {
      console.log(line);
      placeFile(root + '/run/public', 'public', line);
      say('waiting');
    },
    async run(routes) {
      // Publication precedes the capture, so this never overstates the remaining time.
      acquired = Date.now();
      const options = { ...routes, timeoutMs };
      await awaitDownstream(role, options, deadline);
      const server = await listen(options, drive);
      say('listening');
      try {
        await server.afterReplies(role === 'store' || role === 'transfer' ? 2 : 1);
        if (role === 'manager') await server.completed;
      } finally { await server.close(); }
      say('delivered');
    } });
  if (role === 'restore') verified = await restoreArchive();
} catch { verified = false; }
finally {
  archive?.fill(0);
  if (role === 'manager' && !service) rmSync(work + '/synthetic-password', { force: true });
}
const empty = readdirSync(work).length === 0;
console.log('boxp-1285 ' + role + ' finished verified=' + verified + ' empty=' + empty + ' after=' + stage);
process.exit(verified && empty ? 0 : 1);
