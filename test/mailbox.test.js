import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, readdirSync, rmSync } from 'node:fs';
import http from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { Device, LockedBoard } from '../src/locked-board.js';
import { MailboxClient } from '../src/mailbox-client.js';
import { startMailbox } from '../src/mailbox.js';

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
const packet = (text, size = 100) => Buffer.from(text.padEnd(size, '.'));

test('mailbox: devices that are never awake together end up with the same board', async (t) => {
  const box = await mailbox(t);
  const [ana, ben] = [Device.make(), Device.make()];
  const a = await LockedBoard.start(ana);
  const { welcome } = await a.add(ben.card);
  const line = '{"v":3,"id":"one","kind":"ticket.create","payload":{"title":"Surprise party"}}';
  await a.send([line], { name: 'Ana' });
  const anas = client(box, ana);
  await anas.create([ana.card.sign, ben.card.sign]);
  await anas.put(a.packets);

  await box.restart();
  const bens = client(box, ben, anas.id);
  const { packets, next } = await bens.get();
  const b = await LockedBoard.open({ device: ben, welcome, packets });
  assert.deepEqual([...b.changes.values()], [line]);
  await b.send([line, '{"id":"two","kind":"x"}'], { name: 'Ben' });
  await bens.put(b.packets);

  const later = await anas.get(next);
  assert.equal(later.packets.length, b.packets.length - a.packets.length, 'packets it had were not stored twice');
  assert.equal(await a.receive(later.packets), 0);
  assert.deepEqual([...a.changes.keys()].sort(), ['one', 'two']);

  for (const file of readdirSync(box.folder)) {
    const stored = readFileSync(join(box.folder, file));
    for (const word of ['Surprise', 'ticket', '"kind"', 'Ana', 'Ben', a.id ?? 'no id', ana.secret.sign]) {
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
    [{ headers: {} }, 'sign_the_request'],
    [{ headers: { authorization: 'Scope-Device a b c' } }, 'sign_the_request'],
  ];
  for (const [change, error] of tries) {
    const answer = await fetch(`${sent.url}${change.path ?? ''}`, { ...sent.options, ...change });
    assert.deepEqual([answer.status, (await answer.json()).error], [401, error]);
  }
  // Signed for another service, whose owner passes it on to this one.
  const elsewhere = await new Promise((done) => {
    http.get(String(sent.url), { headers: { ...sent.options.headers, host: 'other.example' } }, (answer) => done(answer.statusCode));
  });
  assert.equal(elsewhere, 401);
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
  await one.put([packet('a', 4000)]);
  await one.put([packet('a', 4000)]);
  await assert.rejects(one.put([packet('b', 900), packet('c', 900)]), refused('mailbox_full'));
  assert.equal((await one.get()).packets.length, 1, 'nothing of a refused batch is kept');
  await assert.rejects(two.put([packet('d', 4500)]), refused('server_full'));
  await one.delete();
  await two.put([packet('d', 4500)]);
  await box.restart();
  await assert.rejects(two.put([packet('e', 4500)]), refused('mailbox_full'));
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
