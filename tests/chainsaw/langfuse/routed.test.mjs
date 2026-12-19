import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, mkdir, rename, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { fixture } from './pod-fixture.mjs';
import { roleLink } from '../../../scripts/incident/langfuse-channel.mjs';
import { managementRouteDigest, publishRoutes, mountedRoutes, routedPeers, packPublic }
  from '../../../scripts/incident/langfuse-peers.mjs';

test('one authenticated revision supplies both identities and addresses for the four links', async t => {
  const roles = ['capture','manager','transfer','store','restore'];
  const all = roles.map((r,i) => fixture(r,String(i+1)));
  t.after(() => all.forEach(x => x.local.dispose()));
  const ips = Object.fromEntries(roles.map((r,i) => [r,'192.178.1.'+(i+1)]));
  const setIP = (p, ip) => Object.assign(p.status, { podIP: ip, podIPs: [{ ip }] });
  const inputs = all.map(({ args }) => {
    for (const p of [args.before,args.after]) {
      Object.assign(p, { kind: 'Pod', apiVersion: 'v1' });
      p.metadata.name = 'boxp-1285-'+args.role;
      setIP(p,ips[args.role]);
    }
    args.stream.filename = args.stream.filename.replace(args.stream.pod,args.before.metadata.name);
    args.stream.pod = args.before.metadata.name;
    return args;
  });
  const management = inputs.slice(1);
  const digest = managementRouteDigest(management);
  const changed = structuredClone(management);
  setIP(changed[0].after,'192.178.2.9');
  assert.throws(() => managementRouteDigest(changed));
  const pin = { uid: 'aaaabbbb-1234-1234-1234-123456789abc', resourceVersion: '1' };
  let writes = 0;
  const options = { pin, uid: inputs[0].before.metadata.uid, ip: ips.capture,
    localLine: inputs[0].observed[0], digest, deadline: performance.now()+5000,
    get: async ({ path }) => ({ status: 200, body: structuredClone(management.find(x =>
      path.endsWith('/'+x.before.metadata.name)).before) }),
    patch: async req => {
      writes++;
      return { status: 200, body: { kind: 'ConfigMap', apiVersion: 'v1', immutable: true,
        metadata: { ...pin, resourceVersion: '2', name: 'boxp-1285-public-peers', namespace: 'codex-drive-backup' },
        data: { ticket: 'BOXP-1285', public: req.body[3].value } } };
    } };
  for (const ip of [undefined, ips.manager, '127.0.0.1','192.178.1.999'])
    await assert.rejects(publishRoutes({ ...options, ip }));
  for (const change of [p => setIP(p,'192.178.2.9'), p => p.spec.hostNetwork = true,
    p => p.status.podIPs.push({ ip: '::1' }), p => p.status.podIP = ips.capture])
    await assert.rejects(publishRoutes({ ...options, get: async q => {
      const res = await options.get(q);
      change(res.body);
      return res;
    } }));
  assert.equal(writes,0);
  const data = await publishRoutes(options);
  assert.equal(writes,1);
  const dir = await mkdtemp(tmpdir()+'/routes-');
  t.after(() => rm(dir,{recursive:true,force:true}));
  await mkdir(dir+'/..rev');
  await symlink('..rev',dir+'/..data');
  await writeFile(dir+'/..rev/ticket','BOXP-1285');
  const file = dir+'/..rev/public';

  const read = (i,ip) => (i ? mountedRoutes : routedPeers)(i ? dir : file,
    options.deadline,roles[i],inputs[i].before.metadata.uid,all[i].local,ip);
  // Capture may start before the API container links its complete file.
  await writeFile(dir+'/pending', data);
  const pending = read(0,ips.capture);
  await Promise.all([pending, rename(dir+'/pending',file)]);
  await writeFile(file,'');
  await assert.rejects(read(0,ips.capture));
  await writeFile(file,data);
  const routes = {};
  for (const [i,r] of roles.entries()) {
    await assert.rejects(read(i,'192.178.1.99'));
    routes[r] = await read(i,ips[r]);
    assert.deepEqual(routes[r].ips,ips);
    assert.ok(Object.isFrozen(routes[r].ips));
  }
  for (const [a,b,port] of [['capture','manager',8443],['manager','transfer',8444],
    ['manager','restore',8445],['transfer','store',8446]]) {
    assert.deepEqual(roleLink(a,b,routes[a].ips),{from:a,to:b,source:ips[a],host:ips[b],port});
    assert.deepEqual(routes[a].peer(b).ca,routes[b].peer(a).cert);
  }
  for (const bad of [packPublic(inputs),data+'\n',data.replace(ips.manager,ips.transfer)]) {
    await writeFile(file,bad);
    await assert.rejects(read(0,ips.capture));
    await assert.rejects(read(1,ips.manager));
  }
});

test('private volume publication never replaces or cleans up an earlier file', async t => {
  const { publishLocal } = await import('../../../scripts/incident/langfuse-sidecar.mjs');
  const dir = await mkdtemp(tmpdir()+'/routes-');
  t.after(() => rm(dir,{recursive:true,force:true}));
  const { readFile, readdir, stat } = await import('node:fs/promises');
  const remove = await publishLocal(dir,'first');
  await assert.rejects(publishLocal(dir,'second'));
  assert.deepEqual(await readdir(dir),['capture-local']);
  assert.equal(await readFile(dir+'/capture-local','utf8'),'first');
  assert.equal((await stat(dir+'/capture-local')).mode & 0o777,0o440);
  await remove();
  assert.deepEqual(await readdir(dir),[]);
});
