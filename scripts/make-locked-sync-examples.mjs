#!/usr/bin/env node
/**
 * Writes made-by-the-command-line.json and odd-packets.json in test/locked-sync, which the apps also open.
 * Keys and packets are random, so running it again makes a different, equally good file.
 * The devices in it exist only there.
 */
import { writeFileSync } from 'node:fs';
import { Device, LockedBoard, keyInfo, lock } from '../src/locked-board.js';

const change = (id, value) => JSON.stringify({
  v: 3, id: id.padEnd(26, '0'), ts: '2026-12-27T10:00:00.000Z', actor: 'ana', kind: 'workspace.set', payload: { name: value },
  hlc: '1798365600000-000000',
});
const devices = Object.fromEntries(['Ana', 'Ben', 'Cat', 'Dee'].map((name) => [name, Device.make()]));
const boards = { Ana: await LockedBoard.start(devices.Ana) };
const join = async (name, by) => {
  const { welcome } = await boards[by].add(devices[name].card);
  boards[name] = await LockedBoard.open({ device: devices[name], welcome, packets: boards[by].packets });
};
const logs = {};
const share = async (...names) => {
  const all = names.flatMap((name) => boards[name].packets);
  for (const name of names) {
    await boards[name].receive(all);
    logs[name] = new Map([...(logs[name] ?? []), ...boards[name].changes]);
  }
};
const write = (name, ...lines) => boards[name].send([...(logs[name] ?? new Map()).values(), ...lines], { name: `${name}’s device` });

await write('Ana', change('01A', 'Kitchen “remodel” 🎨'), change('01B', 'x'.repeat(3000)));
await join('Ben', 'Ana');
await write('Ben', change('01C', 'From Ben'));
await share('Ana', 'Ben');
// Cat is removed while Ben, out of touch, lets Dee in. Cat had written something only Ben saw.
await join('Cat', 'Ana');
await share('Ana', 'Ben', 'Cat');
await write('Cat', change('01D', 'From Cat'));
await share('Ben', 'Cat');
await boards.Ana.remove(devices.Cat.id);
await write('Ana', change('01E', 'After Cat'));
await join('Dee', 'Ben');
await share('Ana', 'Ben', 'Dee');
await write('Ben');
await write('Ana');
await share('Ana', 'Ben', 'Dee');
await write('Dee', change('01F', 'From Dee'));
await share('Ana', 'Ben', 'Cat', 'Dee');

const flip = (packet, at) => { const copy = Buffer.from(packet); copy[at] ^= 1; return copy; };
const [start] = boards.Ana.packets;
const forged = [flip(start, 30), flip(start, 200), start.subarray(0, 60)];
const folder = new URL('../test/locked-sync/', import.meta.url);

/** Saves the packets with what each device makes of them, going by this version. */
async function save(file, about, { packets, forged, welcomes }) {
  const viewers = [];
  for (const [name, welcome] of Object.entries(welcomes)) {
    const board = await LockedBoard.open({ device: devices[name], welcome, packets });
    if (board.refused) throw new Error(`${file}: ${name} refuses a good packet`);
    if (await board.receive(forged) !== forged.length) throw new Error(`${file}: ${name} takes a bad packet`);
    viewers.push({
      name, device: devices[name].secret, welcome,
      sees: {
        members: board.members, removed: board.removed, conflicting: board.conflicting, missing: board.missing, names: board.names,
        changes: Object.fromEntries([...board.changes].sort()), canSend: board.canSend, refused: forged.length,
      },
    });
  }
  writeFileSync(new URL(file, folder), `${JSON.stringify({
    about, packets: packets.map((packet) => packet.toString('base64')), forged: forged.map((packet) => packet.toString('base64')), viewers,
  }, null, 2)}\n`);
}

await save('made-by-the-command-line.json', 'Ana starts a board, adds Ben and Cat, and removes Cat while Ben lets Dee in', {
  packets: boards.Ana.packets, forged, welcomes: Object.fromEntries(Object.entries(boards).map(([name, board]) => [name, board.welcome])),
});

// Packets that are locked and signed properly but written in ways no version would. Ordinary
// JSON readers disagree about most of them, so one packet could show two people two boards.
const own = await LockedBoard.start(devices.Ana);
const { welcome } = await own.add(devices.Ben.card);
const key = await devices.Ana.open(own.welcome.sealed, keyInfo(own.id, devices.Ana.id), Buffer.from(own.welcome.key, 'hex'));
const [first, second] = own.packets;
const add = await LockedBoard.open({ device: devices.Ben, welcome, packets: own.packets });
const body = (text) => lock(Buffer.isBuffer(text) ? text : Buffer.from(text), { key, board: own.id, device: devices.Ben });
const about = (more, number = 1) => `{"device":"${devices.Ben.id}","number":${number},"previous":null${more}}`;
const deep = (levels) => `,"later":${'['.repeat(levels)}${']'.repeat(levels)}`;
const lines = [
  change('02A', 'Plain'),
  ` { "id" : "spaces" ,\t"n": -1.50e+3, "big": 1e999 }\r`,
  '{"id":"half","t":"\\ud83d"}', '{"id":"half-in-the-middle","t":"a\\ud83d\\ud83d\\ude00\\udc00b"}',
  '{"id":"\\u0041BC"}', `{"id":"deep","d":${'['.repeat(63)}${']'.repeat(63)}}`,
  // None of these are changes.
  '', '[]', 'null', '{}', '{"id":""}', '{"id":5}', '{"id":"é"}', '{"id":"twice","id":"other"}', '{"id":"n","n":01}', '{"id":"n","n":1.}',
  '{"id":"n","n":+1}', '{"id":"n","n":.5}', '{"id":"n","n":NaN}', '{"id":"n",}', '{"id":"n"} x', "{'id':'n'}", '{"id":"n","t":"\t"}',
  '{"id":"n","t":"\\x"}', '{"id":"n","t":"\\u12g4"}', `{"id":"n","d":${'['.repeat(64)}${']'.repeat(64)}}`, `{"id":"${'n'.repeat(65)}"}`,
  '\ufeff{"id":"mark"}', '{"id":"\\ud83d"}',
  // Two versions of one change: every device keeps the same one.
  '{"id":"two","v":"one"}', '{"id":"two","v":"other"}', '{"id":"two","v":"third"}',
];
const good = body([about(`,"name":"\\u0042en \\ud83c\\udfa8","later":[true,false,null,{"a":2147483647}]`), ...lines].join('\n'));
const bad = [
  about(',"remove":[],"remove":[]'), about(',"later":1.0'), about(',"later":1e3'), about(',"later":-1'), about(',"later":2147483648'),
  about(',"later":01'), about(',"later":"\\ud83d"'), about(',"later":"\t"'), about(', "later":1'), about(deep(64)),
  `\ufeff${about('')}`, `${about('')} `, about('', 0), about('', '"1"'), 'null', '[]', '',
  Buffer.concat([Buffer.from(`${about('')}\n{"id":"n","t":"`), Buffer.from([0xff, 0xc0, 0xaf]), Buffer.from('"}')]),
  Buffer.concat([Buffer.from(`${about('')}\n{"id":"n","t":"`), Buffer.from([0xed, 0xa0, 0xbd]), Buffer.from('"}')]),
].map(body);
await save('odd-packets.json', 'Ben, a member, writes packets no version of Scope would', {
  packets: [first, second, good], forged: bad, welcomes: { Ana: own.welcome, Ben: add.welcome },
});
