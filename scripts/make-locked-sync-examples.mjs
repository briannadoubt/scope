#!/usr/bin/env node
/**
 * Writes test/locked-sync/made-by-the-command-line.json, which the apps also open.
 * Keys and packets are random, so running it again makes a different, equally good file.
 * The devices in it exist only there.
 */
import { writeFileSync } from 'node:fs';
import { Device, LockedBoard } from '../src/locked-board.js';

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
const names = Object.keys(devices);
const everything = [...boards.Ana.packets];
const viewers = [];
for (const name of names) {
  const board = await LockedBoard.open({ device: devices[name], welcome: boards[name].welcome, packets: everything });
  viewers.push({
    name, device: devices[name].secret, welcome: board.welcome,
    sees: {
      members: board.members, removed: board.removed, conflicting: board.conflicting, missing: board.missing, names: board.names,
      changes: Object.fromEntries([...board.changes].sort()), canSend: board.canSend, refused: forged.length,
    },
  });
}
writeFileSync(new URL('../test/locked-sync/made-by-the-command-line.json', import.meta.url), `${JSON.stringify({
  about: 'Ana starts a board, adds Ben and Cat, and removes Cat while Ben lets Dee in',
  packets: everything.map((packet) => packet.toString('base64')), forged: forged.map((packet) => packet.toString('base64')), viewers,
}, null, 2)}\n`);
