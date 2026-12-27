import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, readdirSync, rmSync, statSync } from 'node:fs';
import http from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { Device, LockedBoard } from '../src/locked-board.js';
import { MailboxClient } from '../src/mailbox-client.js';
import { MailboxStore, neighborhood, startMailbox } from '../src/mailbox.js';

async function mailbox(t, options = {}) {
  const folder = mkdtempSync(join(tmpdir(), 'mailbox-'));
  let server = await startMailbox({ file: join(folder, 'box.db'), port: 0, host: '127.0.0.1', ...options });
  const { port } = server.address();
  const stop = () => new Promise((done) => { server.closeAllConnections(); server.close(done); });
  t.after(async () => { await stop(); rmSync(folder, { recursive: true, force: true }); });
  return {
    folder, address: `http://127.0.0.1:${port}`,
    async restart() { await stop(); server = await startMailbox({ file: join(folder, 'box.db'), port, host: '127.0.0.1', ...options }); },
  };
}

const client = (box, device, id = MailboxClient.newId(), more = {}) => new MailboxClient({ address: box.address, id, device, ...more });
const refused = (code) => (error) => { assert.equal(error.code, code); return true; };
const packet = (text, size = 1024) => Buffer.from(text.padEnd(size, '.'));

test('mailbox: devices that are never awake together end up with the same board', async (t) => {
  const box = await mailbox(t);
  const [ana, ben] = [Device.make(), Device.make()];
  const a = await LockedBoard.start(ana);
  const { welcome } = await a.add(ben.card);
  const line = '{"v":3,"id":"one","kind":"ticket.create","payload":{"title":"Surprise party"}}';
  await a.send([line], { name: 'Ana Example' });
  const anas = client(box, ana);
  await anas.create([ana.card.sign, ben.card.sign]);
  await anas.put(a.packets);

  await box.restart();
  const bens = client(box, ben, anas.id);
  const { packets, next } = await bens.get();
  const b = await LockedBoard.open({ device: ben, welcome, packets });
  assert.deepEqual([...b.changes.values()], [line]);
  await b.send([line, '{"id":"two","kind":"x"}'], { name: 'Ben Example' });
  await bens.put(b.packets);

  const later = await anas.get(next);
  assert.equal(later.packets.length, b.packets.length - a.packets.length, 'packets it had were not stored twice');
  assert.equal(await a.receive(later.packets), 0);
  assert.deepEqual([...a.changes.keys()].sort(), ['one', 'two']);

  for (const file of readdirSync(box.folder)) {
    const stored = readFileSync(join(box.folder, file));
    // Three letters turn up by chance in this much locked data, so the names are longer.
    for (const word of ['Surprise', 'ticket', '"kind"', 'Ana Example', 'Ben Example', a.id ?? 'no id', ana.secret.sign]) {
      assert.equal(stored.includes(word), false, `${file} holds ${word}`);
    }
  }
});

test('mailbox: only its devices can use it, and a removed one stays out', async (t) => {
  const box = await mailbox(t);
  const [ana, ben, eve] = [Device.make(), Device.make(), Device.make()];
  const anas = client(box, ana);
  await assert.rejects(anas.get(), refused('no_mailbox'));
  await assert.rejects(anas.create([ben.card.sign]), refused('bad_request'));
  await anas.create([ana.card.sign, ben.card.sign]);
  await assert.rejects(anas.create([ana.card.sign]), refused('mailbox_exists'));
  const [bens, eves] = [client(box, ben, anas.id), client(box, eve, anas.id)];
  await assert.rejects(eves.create([eve.card.sign]), refused('mailbox_exists'));
  for (const ask of [() => eves.get(), () => eves.put([packet('x')]), () => eves.delete(), () => eves.setDevices({ add: [eve.card.sign] })]) {
    await assert.rejects(ask(), refused('not_a_device'));
  }
  await anas.setDevices({ remove: [ben.card.sign] });
  await anas.setDevices({ add: [ben.card.sign] });
  for (const ask of [() => bens.get(), () => bens.put([packet('x')]), () => bens.setDevices({ remove: [ana.card.sign] })]) {
    await assert.rejects(ask(), refused('device_removed'));
  }
});

test('mailbox: a request can only be used as it was signed', async (t) => {
  const box = await mailbox(t);
  const ana = Device.make();
  let sent;
  const anas = client(box, ana, undefined, { fetch: (url, options) => { sent = { url, options }; return fetch(url, options); } });
  await anas.create([ana.card.sign]);
  await anas.put([packet('one')]);
  const tries = [
    [{ body: sent.options.body.replace('b', 'c') }, 'bad_signature'],
    [{ path: '?after=0' }, 'bad_signature'],
    [{ headers: { authorization: sent.options.headers.authorization.replace(/ (\d+) /, (_, time) => ` ${Number(time) - 1} `) } }, 'bad_signature'],
    [{ headers: {} }, 'sign_the_request'],
    [{ headers: { authorization: 'Scope-Device a b c' } }, 'sign_the_request'],
  ];
  for (const [change, error] of tries) {
    const answer = await fetch(`${sent.url}${change.path ?? ''}`, { ...sent.options, ...change });
    assert.deepEqual([answer.status, (await answer.json()).error], [401, error]);
  }
});

/** `fetch` always sends the real host, so this one can pretend. */
const askAs = (host, url, { method, body, headers }) => new Promise((done, failed) => {
  const request = http.request(String(url), { method, headers: { ...headers, host, ...(body && { 'content-length': Buffer.byteLength(body) }) } }, (answer) => {
    let text = '';
    answer.on('data', (part) => { text += part; }).on('end', () => done({ status: answer.statusCode, ...JSON.parse(text) }));
  });
  request.on('error', failed).end(body);
});

test('mailbox: a request meant for another service is refused, whatever host it names', async (t) => {
  const box = await mailbox(t, { publicHost: 'mail.example' });
  const ana = Device.make();
  const via = (host, claims) => client({ address: `http://${host}` }, ana, 'a'.repeat(64), {
    fetch: async (url, options) => {
      const { status, ...answer } = await askAs(claims, `${box.address}${url.pathname}${url.search}`, options);
      return { ok: status < 300, status, json: async () => answer };
    },
  });
  await via('mail.example', 'mail.example').create([ana.card.sign]);
  for (const claims of ['evil.example', 'mail.example']) {
    await assert.rejects(via('evil.example', claims).delete(), refused('bad_signature'));
  }
  await via('mail.example', 'inside-the-proxy').delete();
});

test('mailbox: a device with a wrong clock is told the time', async (t) => {
  const box = await mailbox(t);
  const ana = Device.make();
  const anas = client(box, ana);
  anas.clock = 40 * 60_000;
  await anas.create([ana.card.sign]);
  assert.ok(Math.abs(anas.clock) < 5000);
});

test('mailbox: deleting takes everything out, and it is not filled again', async (t) => {
  const box = await mailbox(t);
  const [ana, ben] = [Device.make(), Device.make()];
  const anas = client(box, ana);
  await anas.create([ana.card.sign, ben.card.sign]);
  await anas.put([packet('REMEMBER-ME', 50_000)]);
  const waiting = assert.rejects(client(box, ben, anas.id).get(1, { wait: true }), refused('mailbox_deleted'));
  await new Promise((done) => { setTimeout(done, 100); });
  await anas.delete();
  await waiting;
  await assert.rejects(anas.create([ana.card.sign]), refused('mailbox_exists'));
  await assert.rejects(anas.get(), refused('mailbox_deleted'));
  for (const file of readdirSync(box.folder)) {
    const stored = readFileSync(join(box.folder, file));
    assert.equal(stored.includes('REMEMBER-ME'), false, file);
    assert.equal(stored.includes(ana.card.sign), false, file);
  }
});

test('mailbox: it has room for so much and no more', async (t) => {
  const box = await mailbox(t, { limit: 5000, total: 8000 });
  const [ana, ben] = [Device.make(), Device.make()];
  const [one, two] = [client(box, ana), client(box, ben)];
  await one.create([ana.card.sign]);
  await two.create([ben.card.sign]);
  await one.put([packet('a', 3000)]);
  await one.put([packet('a', 3000)]);
  await assert.rejects(one.put([packet('b'), packet('c')]), refused('mailbox_full'));
  assert.equal((await one.get()).packets.length, 1, 'nothing of a refused batch is kept');
  await assert.rejects(two.put([packet('d', 4700)]), (error) => ['server_full'].includes(error.code));
  await one.delete();
  await two.put([packet('d', 4700)]);
  await box.restart();
  await assert.rejects(two.put([packet('e', 4700)]), refused('mailbox_full'));
});

test('mailbox: tiny, huge and countless packets are refused, and space is given back', async (t) => {
  const box = await mailbox(t);
  const ana = Device.make();
  const anas = client(box, ana);
  await anas.create([ana.card.sign]);
  await assert.rejects(anas.put([Buffer.from('abc')]), refused('bad_request'));
  await assert.rejects(anas.put(Array.from({ length: 1001 }, (_, i) => packet(`${i}`))), refused('bad_request'));
  await assert.rejects(anas.put([packet('huge', 2 * 1024 * 1024 + 1)]), refused('packet_too_big'));
  await anas.put([packet('one', 2_000_000), packet('two', 2_000_000)]);
  await anas.delete();
  await box.restart();
  assert.ok(statSync(join(box.folder, 'box.db')).size < 200_000);
});

test('mailbox: one address can only add so much in a day', async (t) => {
  const box = await mailbox(t, { limit: 1024 ** 3 });
  const ana = Device.make();
  const anas = client(box, ana);
  await anas.create([ana.card.sign]);
  const fill = async () => { for (let i = 0; i < 80; i += 1) await anas.put([packet(`${i}`, 2_000_000)]); };
  await assert.rejects(fill(), refused('slow_down'));
});

test('mailbox: one that nobody uses is emptied, and only its devices can fill it again', async (t) => {
  const folder = mkdtempSync(join(tmpdir(), 'mailbox-'));
  const store = new MailboxStore(join(folder, 'box.db'));
  t.after(() => { store.close(); rmSync(folder, { recursive: true, force: true }); });
  const id = MailboxClient.newId();
  store.create(id, 'ana', ['ana', 'ben']);
  store.devices(id, { add: [], remove: ['eve'] });
  store.add(id, [packet('one')]);
  const { made } = store.open(id, 'ana');
  store.emptyUnused(Date.now() + 179 * 86_400_000);
  assert.equal(store.list(id, 0).packets.length, 1);
  store.emptyUnused(Date.now() + 182 * 86_400_000);
  assert.equal(store.used, 0);
  assert.throws(() => store.open(id, 'ana'), refused('no_mailbox'));
  for (const stranger of ['eve', 'zed']) assert.throws(() => store.create(id, stranger, [stranger]), refused('mailbox_exists'));
  store.create(id, 'ben', ['ben', 'ana', 'eve']);
  assert.notEqual(store.open(id, 'ana').made, made);
  assert.throws(() => store.open(id, 'eve'), refused('device_removed'));
});

test('mailbox: an upload from someone it doesn’t know is turned away before it arrives', async (t) => {
  const box = await mailbox(t);
  const [ana, eve] = [Device.make(), Device.make()];
  const anas = client(box, ana);
  await anas.create([ana.card.sign]);
  const start = (headers) => new Promise((done, failed) => {
    const request = http.request(`${box.address}/boxes/${anas.id}/packets`, { method: 'POST', headers: { ...headers, 'content-length': 4_000_000 } }, (answer) => {
      let text = '';
      answer.on('data', (part) => { text += part; }).on('end', () => { request.destroy(); done(JSON.parse(text).error); });
    });
    request.on('error', failed).write('x'.repeat(1000));
  });
  assert.equal(await start({}), 'sign_the_request');
  const { sign } = eve.card;
  assert.equal(await start({ authorization: `Scope-Device ${sign} ${Date.now()} ${Buffer.alloc(64, 1).toString('base64')}` }), 'not_a_device');
});

test('mailbox: one address can’t take every place to meet or to wait', async (t) => {
  const box = await mailbox(t, { proxy: true });
  const from = (address) => ({ headers: { 'x-forwarded-for': address } });
  const meet = (address) => fetch(`${box.address}/meetings/${MailboxClient.newId()}`, {
    ...from(address), method: 'POST', body: JSON.stringify({ note: 'aGk=' }),
  }).then((answer) => answer.status);
  // The same home, whatever the end of its address.
  for (let i = 0; i < 10; i += 1) assert.equal(await meet(`2001:db8:1:2::${i + 1}`), 200);
  assert.equal(await meet('2001:db8:1:2:9:9:9:9'), 503);
  assert.equal(await meet('2001:db8:1:3::1'), 200);

  const stop = new AbortController();
  const wait = (address) => fetch(`${box.address}/meetings/${'b'.repeat(64)}?wait=1`, { ...from(address), signal: stop.signal })
    .then(() => 'answered', () => 'waited');
  const mine = Array.from({ length: 20 }, () => wait('192.0.2.1'));
  await new Promise((done) => { setTimeout(done, 200); });
  assert.equal(await wait('::ffff:192.0.2.1'), 'answered');
  const other = wait('192.0.2.2');
  await new Promise((done) => { setTimeout(done, 200); });
  stop.abort();
  assert.deepEqual(new Set(await Promise.all([...mine, other])), new Set(['waited']));
});

test('mailbox: addresses of one home count as one', () => {
  for (const [address, home] of [
    ['192.0.2.1', '192.0.2.1'], ['::ffff:192.0.2.1', '192.0.2.1'], ['2001:db8:1:2:3:4:5:6', '2001:db8:1:2::/64'],
    ['2001:DB8:0001:2::1', '2001:db8:1:2::/64'], ['2001:db8::1', '2001:db8:0:0::/64'], ['::1', '0:0:0:0::/64'], ['fe80::1%en0', 'fe80:0:0:0::/64'],
  ]) assert.equal(neighborhood(address), home);
});

test('mailbox: big boards come in pages, and a waiting device hears at once', async (t) => {
  const box = await mailbox(t);
  const ana = Device.make();
  const anas = client(box, ana);
  await anas.create([ana.card.sign]);
  const packets = Array.from({ length: 24 }, (_, i) => packet(`packet ${i}`, 400_000));
  await anas.put(packets);
  const all = await anas.get();
  assert.ok(all.packets.length === 24 && all.packets.every((found, i) => found.equals(packets[i])));
  const waiting = anas.get(all.next, { wait: true });
  await new Promise((done) => { setTimeout(done, 100); });
  const start = Date.now();
  await anas.put([packet('new')]);
  assert.equal((await waiting).packets.length, 1);
  assert.ok(Date.now() - start < 1000);
});

test('mailbox: one address can only ask so often', async (t) => {
  const box = await mailbox(t);
  const answers = [];
  for (let i = 0; i < 340; i += 20) {
    answers.push(...await Promise.all(Array.from({ length: 20 }, () => fetch(`${box.address}/`).then((a) => a.arrayBuffer().then(() => a)))));
  }
  const slow = answers.find((answer) => answer.status === 429);
  assert.ok(slow && Number(slow.headers.get('retry-after')) >= 1);
  assert.equal(answers[0].status, 200);
});

test('mailbox: devices sharing a code can leave notes, and a second answer shows', async (t) => {
  const box = await mailbox(t);
  const id = MailboxClient.newId();
  const at = (path = '') => `${box.address}/meetings/${id}${path}`;
  const say = (text) => fetch(at(), { method: 'POST', body: JSON.stringify({ note: Buffer.from(text).toString('base64') }) });
  assert.deepEqual(await (await fetch(at())).json(), { notes: [] });
  const waiting = fetch(at('?after=0&wait=1')).then((answer) => answer.json());
  await new Promise((done) => { setTimeout(done, 100); });
  await say('phone');
  assert.equal((await waiting).notes.length, 1);
  await say('phone');
  await say('stranger');
  assert.equal((await (await fetch(at())).json()).notes.length, 2);
  for (let i = 0; i < 4; i += 1) assert.equal((await say(`more ${i}`)).status, 200);
  assert.equal((await say('too many')).status, 409);
  assert.equal((await fetch(`${box.address}/meetings/short`)).status, 404);
});

test('mailbox: a hosted hub serves one next to its own sign-in', async (t) => {
  const { createTempScope } = await import('./helpers.js');
  const { WorkspaceManager } = await import('../src/workspaces.js');
  const { startServer } = await import('../src/server.js');
  const scope = createTempScope();
  const mgr = new WorkspaceManager();
  mgr.attach(scope.scopeDir, { persist: false, broadcast: false });
  process.env.SCOPE_MAILBOX = '1';
  const server = await startServer({ workspaces: mgr, port: 0, silent: true, discoverable: false, tls: false, cloud: true });
  delete process.env.SCOPE_MAILBOX;
  t.after(async () => { server.closeAllConnections(); await new Promise((done) => { server.close(done); }); scope.cleanup(); });
  const hub = `http://127.0.0.1:${server.address().port}`;
  const ana = Device.make();
  const anas = client({ address: `${hub}/mailbox` }, ana);
  await anas.create([ana.card.sign]);
  await anas.put([packet('one')]);
  assert.equal((await anas.get()).packets.length, 1);
  assert.equal((await fetch(`${hub}/api/board`)).status, 401);
});
