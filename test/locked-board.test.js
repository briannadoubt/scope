import test from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';

import { createTempScope } from './helpers.js';
import { Device, LockedBoard } from '../src/locked-board.js';
import { makeEvent, nextStamp } from '../src/event-schema.js';
import { replayInto } from '../src/replay.js';
import { listTickets } from '../src/repo.js';

const line = (id, more = {}) => JSON.stringify({ id, kind: 'comment.add', ...more });
const ids = (board) => [...board.changes.keys()].sort();

/** A device with its own copy of the board, which only meets others when told to. */
async function phone(name, other) {
  const device = Device.make();
  const phone = { name, device, log: new Map() };
  phone.board = other
    ? await LockedBoard.open({ device, welcome: (await other.board.add(device.card)).welcome })
    : await LockedBoard.start(device);
  phone.write = (...lines) => lines.forEach((text) => phone.log.set(JSON.parse(text).id, text));
  phone.send = async () => {
    const made = await phone.board.send(phone.log.values(), { name });
    phone.take();
    return made;
  };
  phone.take = () => { for (const [id, text] of phone.board.changes) if (!phone.log.has(id)) phone.log.set(id, text); };
  phone.hear = async (packets) => { const refused = await phone.board.receive(packets); phone.take(); return refused; };
  return phone;
}

async function meet(...phones) {
  for (let round = 0; round < 6; round += 1) {
    for (const phone of phones) await phone.send();
    const all = phones.flatMap((phone) => phone.board.packets);
    const before = phones.map((phone) => phone.board.packets.length).join();
    for (const phone of phones) await phone.hear(all);
    if (phones.map((phone) => phone.board.packets.length).join() === before) return;
  }
}

function random(seed) {
  let state = seed;
  return () => { state = (Math.imul(state, 1664525) + 1013904223) >>> 0; return state / 2 ** 32; };
}

function shuffled(items, next) {
  return items.map((item) => [next(), item]).sort((a, b) => a[0] - b[0]).map(([, item]) => item);
}

test('the shared packets open the same way everywhere', async (t) => {
  const folder = new URL('./locked-sync/', import.meta.url);
  const files = readdirSync(folder).filter((name) => name.endsWith('.json'));
  assert.ok(files.length >= 2);
  for (const file of files) {
    const example = JSON.parse(readFileSync(new URL(file, folder), 'utf8'));
    for (const viewer of example.viewers) {
      await t.test(`${file}: ${viewer.name}`, async () => {
        for (let seed = 1; seed <= 8; seed += 1) {
          const packets = shuffled([...example.packets, ...example.forged], random(seed)).map((p) => Buffer.from(p, 'base64'));
          const board = await LockedBoard.open({ device: new Device(viewer.device), welcome: viewer.welcome });
          let refused = 0;
          for (const packet of packets) refused += await board.receive([packet]);
          assert.deepEqual({
            members: board.members, removed: board.removed, conflicting: board.conflicting, missing: board.missing,
            names: board.names, changes: Object.fromEntries([...board.changes].sort()), canSend: board.canSend, refused,
          }, viewer.sees);
        }
      });
    }
  }
});

test('nothing readable leaves the device', async () => {
  const ana = await phone('Ana’s secret phone');
  const ben = await phone('Bens-tablet', ana);
  ana.write(line('01SECRETCHANGE', { payload: { title: 'Surprise party', ticketId: '01TICKET' }, actor: 'ana', ts: '2026-12-27' }));
  await meet(ana, ben);
  const words = ['Surprise', 'party', 'secret', 'tablet', '01SECRETCHANGE', '01TICKET', 'comment.add', 'payload', 'ana', '2026-12-27',
    'device', 'number', ana.device.id, ben.device.id, ana.board.id, ...Object.values(ana.device.card), ...Object.values(ana.device.secret)];
  for (const packet of ana.board.packets) {
    for (const word of words) {
      for (const form of [word, Buffer.from(word).toString('base64').slice(0, -4), Buffer.from(word).toString('hex')]) {
        if (form.length > 3) assert.ok(!packet.includes(form), `${word} can be read`);
      }
      if (/^[0-9a-f]{32,}$/.test(word)) assert.ok(!packet.includes(Buffer.from(word, 'hex')), `${word} can be read`);
    }
  }
});

test('packets are rounded up, and no two look alike', async () => {
  const lengths = new Set();
  const seen = new Set();
  for (const size of [1, 100, 400, 700]) {
    const ana = await phone('Ana');
    ana.write(line('a', { text: 'x'.repeat(size) }));
    const [packet] = await ana.send();
    lengths.add(packet.length);
    seen.add(packet.subarray(17, 81).toString('hex'));
  }
  assert.deepEqual([...lengths], [1024 + 49 + 16]);
  assert.equal(seen.size, 4);
});

test('an altered packet is refused, wherever it was altered', async () => {
  const ana = await phone('Ana');
  const ben = await phone('Ben', ana);
  ana.write(line('a'));
  const [packet] = await ana.send();
  await ben.hear(ana.board.packets.filter((p) => !p.equals(packet)));
  for (const at of [17, 48, 49, 120, 700, packet.length - 1]) {
    const altered = Buffer.from(packet);
    altered[at] ^= 1;
    assert.equal(await ben.hear([altered]), 1, `byte ${at}`);
  }
  for (const cut of [0, 1, 16, 48, 64]) assert.equal(await ben.hear([packet.subarray(0, cut)]), 1, `${cut} bytes`);
  assert.deepEqual(ids(ben.board), []);
  assert.equal(await ben.hear([packet, packet]), 0);
  assert.deepEqual(ids(ben.board), ['a']);
});

test('a packet for one board is refused on another', async () => {
  const ana = await phone('Ana');
  ana.write(line('a'));
  await ana.send();
  const other = await LockedBoard.start(ana.device);
  await other.receive(ana.board.packets);
  assert.deepEqual(ids(other), []);
  assert.deepEqual(other.members, [ana.device.id]);
});

test('someone who was never added can’t open a board or join it', async () => {
  const ana = await phone('Ana');
  ana.write(line('a'));
  await ana.send();
  const eve = Device.make();
  await assert.rejects(LockedBoard.open({ device: eve, welcome: ana.board.welcome }), /another device/);
  // Even holding the first key, a device nobody added can't write.
  const { welcome } = await (await phone('Ana’s copy')).board.add(eve.card);
  await assert.rejects((await LockedBoard.open({ device: eve, welcome })).add(Device.make().card));
});

test('every device’s keys are saved whole', () => {
  for (let count = 0; count < 1500; count += 1) {
    const { secret, id } = Device.make();
    for (const key of Object.values(secret)) assert.equal(Buffer.from(key, 'base64').length, 32);
    assert.equal(new Device(secret).id, id);
  }
});

test('a removed device can’t read anything new or change anything', async () => {
  const ana = await phone('Ana');
  const ben = await phone('Ben', ana);
  const cat = await phone('Cat', ana);
  ana.write(line('before'));
  await meet(ana, ben, cat);
  await ana.board.remove(ben.device.id);
  ana.write(line('after'));
  await meet(ana, cat);
  ben.write(line('late'));
  assert.equal((await ben.send()).length, 1, 'Ben doesn’t know yet');
  await meet(ana, ben, cat);
  assert.deepEqual(ids(ben.board), ['before']);
  assert.equal(ben.board.canSend, false);
  for (const phone of [ana, cat]) {
    assert.deepEqual(ids(phone.board), ['after', 'before']);
    assert.deepEqual(phone.board.removed, [ben.device.id]);
  }
  await assert.rejects(ana.board.add(ben.device.card), /already added once/);
});

test('changes someone already had from a removed device reach everyone', async () => {
  const ana = await phone('Ana');
  const ben = await phone('Ben', ana);
  const cat = await phone('Cat', ana);
  await meet(ana, ben, cat);
  ben.write(line('from-ben'));
  await meet(ben, cat);
  await ana.board.remove(ben.device.id);
  await meet(ana, cat);
  assert.deepEqual(ids(ana.board), ['from-ben']);
  assert.deepEqual(ids(cat.board), ['from-ben']);
});

test('two removals at once leave one key that neither removed device has', async () => {
  const ana = await phone('Ana');
  const others = [];
  for (const name of ['Ben', 'Cat', 'Dee']) others.push(await phone(name, ana));
  const [ben, cat, dee] = others;
  await meet(ana, ...others);
  await ana.board.remove(ben.device.id);
  await cat.board.remove(dee.device.id);
  await meet(ana, cat);
  ana.write(line('new'));
  await meet(ana, cat);
  await ben.hear(ana.board.packets);
  await dee.hear(ana.board.packets);
  assert.deepEqual([ana, cat, ben, dee].map((p) => ids(p.board)), [['new'], ['new'], [], []]);
});

test('two devices that remove each other are both out', async () => {
  const ana = await phone('Ana');
  const ben = await phone('Ben', ana);
  const cat = await phone('Cat', ana);
  await meet(ana, ben, cat);
  await ana.board.remove(ben.device.id);
  await ben.board.remove(ana.device.id);
  await meet(ana, ben, cat);
  for (const { board } of [ana, ben, cat]) assert.deepEqual(board.members, [cat.device.id]);
});

test('a removed device can’t let another one in', async () => {
  const ana = await phone('Ana');
  const ben = await phone('Ben', ana);
  await meet(ana, ben);
  await ana.board.remove(ben.device.id);
  const eve = await phone('Eve', ben);
  await eve.hear(ben.board.packets);
  eve.write(line('from-eve'));
  await eve.send();
  ana.write(line('secret'));
  await meet(ana, eve);
  assert.deepEqual(ids(ana.board), ['secret']);
  assert.deepEqual(ids(eve.board), []);
  assert.deepEqual(ana.board.members, [ana.device.id]);
});

test('a device added while another is removed can still read everything', async () => {
  const ana = await phone('Ana');
  const ben = await phone('Ben', ana);
  const cat = await phone('Cat', ana);
  await meet(ana, ben, cat);
  await ana.board.remove(cat.device.id);
  ana.write(line('after'));
  await ana.send();
  const dee = await phone('Dee', ben);
  await meet(ana, ben, dee);
  assert.deepEqual(ids(dee.board), ['after']);
});

test('missing packets are noticed', async () => {
  const ana = await phone('Ana');
  const ben = await phone('Ben', ana);
  const cat = await phone('Cat', ana);
  await meet(ana, ben, cat);
  const had = ana.board.packets;
  ana.write(line('1'));
  const [first] = await ana.send();
  ana.write(line('2'));
  const [second] = await ana.send();
  await cat.hear([second]);
  const upTo = Object.values(cat.board.missing)[0];
  assert.deepEqual(cat.board.missing, { [ana.device.id]: upTo });
  assert.deepEqual(ids(cat.board), [], 'a later packet waits for the one before it');
  // The newest packets are hidden, but Ben mentions having seen them.
  const dan = await phone('Dan', ana);
  await ben.hear(ana.board.packets);
  ben.write(line('b'));
  await ben.send();
  await dan.hear([...had, ...ben.board.packets.filter((p) => !p.equals(first) && !p.equals(second))]);
  assert.ok(ana.device.id in dan.board.missing);
  await cat.hear([first]);
  assert.deepEqual(cat.board.missing, {});
  assert.deepEqual(ids(cat.board), ['1', '2']);
});

test('a device that uses one number twice is stopped, and nothing already used is lost', async () => {
  const ana = await phone('Ana');
  const ben = await phone('Ben', ana);
  await meet(ana, ben);
  const twin = await LockedBoard.open({ device: ben.device, welcome: ben.board.welcome, packets: ben.board.packets });
  ben.write(line('one'));
  await ben.send();
  await ana.hear(ben.board.packets);
  const other = await twin.send([line('two')]);
  await ana.hear(other);
  assert.deepEqual(ana.board.conflicting, [ben.device.id]);
  assert.deepEqual(ids(ana.board), []);
  await ana.send();
  assert.deepEqual(ids(ana.board), ['one']);
  await ben.hear(ana.board.packets);
  assert.equal(ben.board.canSend, false);
});

test('a packet from a newer version is kept, and check-ins are never sent', async () => {
  const ana = await phone('Ana');
  const newer = Buffer.alloc(1200, 7);
  newer[0] = 2;
  assert.equal(await ana.hear([newer]), 0);
  assert.equal(ana.board.needsUpdate, true);
  assert.ok(ana.board.packets.some((packet) => packet.equals(newer)));
  ana.write(JSON.stringify({ id: 'here', kind: 'agent.heartbeat' }), line('gone'));
  await ana.send();
  assert.deepEqual(ids(ana.board), ['gone']);
  assert.deepEqual(await ana.send(), []);
});

test('a big board is sent in pieces, each change exactly as it was written', async () => {
  const ana = await phone('Ana');
  const odd = '{"id":"odd", "kind":"x",  "n":1.0, "t":"\\u00e9 \u2028 é"}';
  ana.write(odd, ...Array.from({ length: 3000 }, (_, n) => line(`c${n}`, { text: 'x'.repeat(300) })));
  assert.ok((await ana.send()).length >= 4);
  const ben = await phone('Ben', ana);
  await ben.hear(ana.board.packets);
  assert.equal(ben.board.changes.size, 3001);
  assert.equal(ben.board.changes.get('odd'), odd);
});

test('edits made apart give the same board on both devices, with both in the history', async () => {
  const ana = await phone('Ana');
  const ben = await phone('Ben', ana);
  let clock = Date.parse('2026-12-27T10:00:00.000Z');
  const change = (phone, kind, payload) => {
    clock += 1000;
    const latest = [...phone.log.values()].map((text) => JSON.parse(text).hlc).sort().at(-1) ?? null;
    phone.write(JSON.stringify({
      ...makeEvent(kind, payload, { actor: phone.name, ts: new Date(clock).toISOString() }), hlc: nextStamp(latest, clock),
    }));
  };
  const ticketId = '01KE000000000000000000000A';
  change(ana, 'workspace.init', { key: 'KR', name: 'Kitchen' });
  change(ana, 'ticket.create', {
    ticketId, number: 1, keyPrefix: 'KR', ticketType: 'story', title: 'Paint', description: '', status: 'todo',
    priority: 'medium', parentId: null, branch: null, prUrl: null, assignee: null, labels: [],
  });
  await meet(ana, ben);
  change(ana, 'ticket.set_field', { ticketId, field: 'title', value: 'Paint the wall' });
  change(ben, 'ticket.set_field', { ticketId, field: 'title', value: 'Paint the door' });
  change(ben, 'ticket.set_field', { ticketId, field: 'status', value: 'done' });
  await meet(ana, ben);
  const boards = [ana, ben].map((phone) => {
    const { db, cleanup } = createTempScope();
    try {
      replayInto(db, [...phone.log.values()].map((text) => JSON.parse(text)));
      return {
        tickets: listTickets(db).map(({ title, status }) => [title, status]),
        history: db.prepare("SELECT new_value FROM ticket_history WHERE field = 'title' ORDER BY id").pluck().all(),
      };
    } finally { cleanup(); }
  });
  assert.deepEqual(boards[0], boards[1]);
  assert.deepEqual(boards[0].tickets, [['Paint the door', 'done']]);
  for (const title of ['Paint the wall', 'Paint the door']) assert.ok(boards[0].history.includes(title));
});

test('devices that come, go and miss each other always end up the same', async () => {
  for (let seed = 1; seed <= 25; seed += 1) {
    const next = random(seed);
    const pick = (list) => list[Math.floor(next() * list.length)];
    const phones = [await phone('p0')];
    const written = new Map();
    for (let step = 0; step < 40; step += 1) {
      const one = pick(phones);
      const luck = next();
      if (luck < 0.45) {
        const id = `s${seed}-${step}`;
        one.write(line(id));
        written.set(id, one);
        if (next() < 0.7) await one.send();
      } else if (luck < 0.85) {
        const other = pick(phones);
        await other.hear(shuffled(one.board.packets, next).filter(() => next() < 0.8));
      } else if (luck < 0.95 && phones.length < 6 && one.board.canSend) {
        phones.push(await phone(`p${phones.length}`, one));
      } else if (one.board.canSend && one.board.members.length > 2) {
        await one.board.remove(pick(one.board.members.filter((id) => id !== one.device.id)));
      }
    }
    await meet(...phones);
    const here = phones.filter((phone) => phone.board.canSend);
    // Devices that are out can't read later packets, but they do know they are out.
    if (!here.length) {
      // Devices that removed each other at the same time are all out.
      const removed = new Set(phones.flatMap((phone) => phone.board.removed));
      assert.ok(phones.every(({ device, board }) => removed.has(device.id) || !board.members.includes(device.id)), `seed ${seed}`);
      continue;
    }
    const facts = here.map(({ board }) => JSON.stringify([board.members, board.removed, board.conflicting]));
    assert.equal(new Set(facts).size, 1, `seed ${seed}: devices disagree about who is here`);
    assert.deepEqual(here.map((phone) => phone.device.id).sort(), here[0].board.members, `seed ${seed}`);
    for (const phone of here) {
      assert.deepEqual(ids(phone.board), ids(here[0].board), `seed ${seed}`);
      assert.deepEqual([...phone.log.keys()].sort(), ids(phone.board), `seed ${seed}: log and packets differ`);
      assert.deepEqual(phone.board.missing, {}, `seed ${seed}`);
      assert.equal(phone.board.refused ?? 0, 0, `seed ${seed}`);
    }
    for (const [id, writer] of written) if (writer.board.canSend) assert.ok(here[0].board.changes.has(id), `seed ${seed}: ${id} lost`);
  }
});
