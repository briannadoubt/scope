import crypto from 'node:crypto';
import { Aes256Gcm, CipherSuite, DhkemP256HkdfSha256, HkdfSha256 } from '@hpke/core';

import { readChange, readHeader } from './locked-json.js';

/**
 * Locks a board's changes so only its own devices can open them, and works out
 * which packets from which devices count. `docs/locked-sync-format.md` is the format.
 *
 * Nothing here stores or sends anything: the caller saves `packets` and the welcome,
 * and saves new packets before sending them.
 */

const VERSION = 1;
const HEADER = 1 + 16 + 32;
const TAG = 16;
const SMALLEST = 1024;
/** Roughly how much one packet holds, so a big board is sent in pieces. */
const PACKET_BYTES = 256 * 1024;
/** A bigger change stays on this device, so that it can't hold up the others in a mailbox. */
const CHANGE_BYTES = 1024 * 1024;
/** Kinds that say what a device is doing right now, not what changed. */
const STAYS_HERE = new Set(['agent.heartbeat']);

const suite = new CipherSuite({
  kem: new DhkemP256HkdfSha256(), kdf: new HkdfSha256(), aead: new Aes256Gcm(),
});

const label = (text) => Buffer.from(`${text}\0`);
const sha256 = (...parts) => crypto.createHash('sha256').update(Buffer.concat(parts)).digest();
const hex = (text) => Buffer.from(text, 'hex');
const base64 = (text) => Buffer.from(text, 'base64');
/** Strict, so every version of Scope accepts exactly the same packets. */
const isBase64 = (value, length) => typeof value === 'string' && base64(value).length === length
  && base64(value).toString('base64') === value;
const isHex = (value, bytes) => typeof value === 'string' && value.length === bytes * 2 && /^[0-9a-f]+$/.test(value);
const isCount = (value) => typeof value === 'number';
const listOf = (value) => (Array.isArray(value) ? value : []).filter((item) => item && typeof item === 'object');

// Devices ------------------------------------------------------------------

/** A device's keys. `sign` and `seal` are its private keys, as base64. */
export class Device {
  constructor({ sign, seal }) {
    const point = (secret) => {
      const curve = crypto.createECDH('prime256v1');
      curve.setPrivateKey(base64(secret));
      return curve.getPublicKey();
    };
    this.secret = { sign, seal };
    this.card = { sign: point(sign).toString('base64'), seal: point(seal).toString('base64') };
    this.id = deviceId(this.card);
    this.signingKey = crypto.createPrivateKey({
      format: 'jwk', key: { ...jwk(this.card.sign), d: base64(sign).toString('base64url') },
    });
  }

  static make() {
    const secret = () => {
      const curve = crypto.createECDH('prime256v1');
      curve.generateKeys();
      // It leaves out leading zeros, so about one key in 256 is short.
      return Buffer.concat([Buffer.alloc(32), curve.getPrivateKey()]).subarray(-32).toString('base64');
    };
    return new Device({ sign: secret(), seal: secret() });
  }

  async open(sealed, info, about) {
    const recipientKey = await suite.kem.deserializePrivateKey(bytes(base64(this.secret.seal)));
    const data = base64(sealed);
    return Buffer.from(await suite.open(
      { recipientKey, enc: bytes(data.subarray(0, 65)), info: bytes(info) }, bytes(data.subarray(65)), bytes(about),
    ));
  }
}

/** A copy, because the encryption library reads the whole buffer behind a slice. */
const bytes = (buffer) => new Uint8Array(buffer).buffer;

const jwk = (publicKey) => {
  const point = base64(publicKey);
  return {
    kty: 'EC', crv: 'P-256', x: point.subarray(1, 33).toString('base64url'), y: point.subarray(33).toString('base64url'),
  };
};

export const deviceId = (card) =>
  sha256(label('scope device v1'), base64(card.sign), base64(card.seal)).subarray(0, 16).toString('hex');

/** A device's public keys, ready to use, or null if they aren't two P-256 points. */
function readCard(card) {
  try {
    const verifyKey = [card.sign, card.seal].map((key) => {
      if (!isBase64(key, 65) || base64(key)[0] !== 4) throw new Error('not a public key');
      return crypto.createPublicKey({ format: 'jwk', key: jwk(key) });
    })[0];
    return { id: deviceId(card), sign: card.sign, seal: card.seal, verifyKey };
  } catch {
    return null;
  }
}

// Packets ------------------------------------------------------------------

const keyId = (key) => sha256(label('scope key id v1'), key).subarray(0, 16).toString('hex');

function paddedLength(length) {
  const size = Math.max(length, SMALLEST);
  const exponent = Math.floor(Math.log2(size));
  const step = 2 ** (exponent - Math.floor(Math.log2(exponent)) - 1);
  return Math.ceil(size / step) * step;
}

function lockWith(key, board, header) {
  const made = Buffer.from(crypto.hkdfSync(
    'sha256', key, header.subarray(17), Buffer.concat([label('scope packet v1'), hex(board)]), 44,
  ));
  return [made.subarray(0, 32), made.subarray(32)];
}

const signedBytes = (board, header, body) =>
  Buffer.concat([label('scope signature v1'), hex(board), header, body]);

/** Exported for the shared examples, which need packets no version would make. */
export function lock(body, { key, board, device }) {
  const header = Buffer.concat([Buffer.from([VERSION]), hex(keyId(key)), crypto.randomBytes(32)]);
  const signature = crypto.sign('sha256', signedBytes(board, header, body), {
    key: device.signingKey, dsaEncoding: 'ieee-p1363',
  });
  const inside = Buffer.alloc(paddedLength(68 + body.length));
  signature.copy(inside);
  inside.writeUInt32BE(body.length, 64);
  body.copy(inside, 68);
  const cipher = crypto.createCipheriv('aes-256-gcm', ...lockWith(key, board, header));
  cipher.setAAD(header);
  return Buffer.concat([header, cipher.update(inside), cipher.final(), cipher.getAuthTag()]);
}

/** What a packet holds, before its signature is checked. Throws if it was altered. */
function unlock(packet, key, board) {
  const header = packet.subarray(0, HEADER);
  const cipher = crypto.createDecipheriv('aes-256-gcm', ...lockWith(key, board, header), { authTagLength: TAG });
  cipher.setAAD(header);
  cipher.setAuthTag(packet.subarray(-TAG));
  const inside = Buffer.concat([cipher.update(packet.subarray(HEADER, -TAG)), cipher.final()]);
  const length = inside.readUInt32BE(64);
  if (68 + length > inside.length) throw new Error('body too long');
  const body = inside.subarray(68, 68 + length);
  const [first, ...lines] = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(body).split('\n');
  const about = readHeader(first);
  if (!isHex(about?.device, 16) || !isCount(about.number) || about.number < 1) throw new Error('no author');
  const signed = signedBytes(board, header, body);
  return {
    about, changes: lines.map(changeIn).filter(Boolean), signed, signature: inside.subarray(0, 64), fingerprint: sha256(signed).toString('hex'),
  };
}

/** A change as it was written, or null. `hash` tells two versions of one change apart. */
function changeIn(line) {
  const change = readChange(line);
  return change && { ...change, line, hash: sha256(Buffer.from(line)).toString('hex') };
}

/**
 * Every device has to keep the same one if a change ever has two versions. A log that
 * merges `changes` uses this too.
 */
export const versionToKeep = (one, other) =>
  (sha256(Buffer.from(one)).compare(sha256(Buffer.from(other))) <= 0 ? one : other);

// Boards -------------------------------------------------------------------

export class LockedBoard {
  /** Packets by hash: `{ bytes, content, state }`, state being waiting or genuine. */
  #packets = new Map();
  #keys = new Map();

  constructor({ device, welcome }) {
    this.device = device;
    this.welcome = welcome;
    this.id = welcome.board;
  }

  /** A board only `device` can open so far. Its first packet is in `packets`. */
  static async start(device) {
    const random = crypto.randomBytes(16);
    const { sign, seal } = device.card;
    const id = sha256(label('scope board v1'), base64(sign), base64(seal), random).toString('hex');
    const key = crypto.randomBytes(32);
    const board = await LockedBoard.open({ device, welcome: await welcomeTo(readCard(device.card), id, key) });
    await board.#add({ start: { sign, seal, random: random.toString('base64') } });
    return board;
  }

  /** A board from what was saved, or from the welcome another device made. */
  static async open({ device, welcome, packets = [] }) {
    const board = new LockedBoard({ device, welcome });
    const first = await openKey(device, welcome.board, welcome);
    if (!first) throw new Error('This welcome is for another device.');
    board.firstKey = welcome.key;
    board.#keys.set(welcome.key, first);
    await board.receive(packets);
    return board;
  }

  hasKeyFor(packet) { return this.#keys.has(packet.subarray(1, 17).toString('hex')); }

  get packets() { return [...this.#packets.values()].map((packet) => packet.bytes); }

  /** Takes in packets in any order. Returns how many were refused as altered or forged. */
  async receive(packets) {
    const before = this.refused ?? 0;
    this.refused = before;
    for (const packet of packets) {
      const data = Buffer.from(packet);
      const hash = sha256(data).toString('hex');
      if (this.#packets.has(hash)) continue;
      if (data.length < 1) this.refused += 1;
      else this.#packets.set(hash, { bytes: data, state: 'waiting' });
    }
    await this.#workOut();
    return this.refused - before;
  }

  // What counts ------------------------------------------------------------

  async #workOut() {
    const known = new Map();
    let starter = null;
    const learn = (card, by) => {
      const read = readCard(card);
      if (!read) return false;
      if (!known.has(read.id)) known.set(read.id, { ...read, addedBy: [] });
      if (by) known.get(read.id).addedBy.push(by);
      return true;
    };

    // Opening a packet can bring a key or a device that opens another one.
    const read = new Set();
    for (let changed = true; changed;) {
      changed = false;
      for (const [hash, packet] of this.#packets) {
        if (read.has(hash)) continue;
        if (packet.bytes[0] !== VERSION) { packet.newer = true; continue; }
        if (!packet.content) {
          const key = this.#keys.get(packet.bytes.subarray(1, 17).toString('hex'));
          if (!key && packet.bytes.length >= HEADER + TAG) continue;
          try { packet.content = unlock(packet.bytes, key, this.id); } catch { this.#refuse(hash); continue; }
        }
        const { about, signed, signature } = packet.content;
        if (about.start && about.number === 1 && this.#startsThisBoard(about)) learn(about.start);
        const author = known.get(about.device);
        if (!author) continue;
        if (packet.state !== 'genuine') {
          if (!crypto.verify('sha256', signed, { key: author.verifyKey, dsaEncoding: 'ieee-p1363' }, signature)) {
            this.#refuse(hash);
            continue;
          }
          packet.state = 'genuine';
        }
        read.add(hash);
        changed = true;
        if (about.start && about.number === 1 && this.#startsThisBoard(about)) starter = about.device;
        for (const card of listOf(about.add)) learn(card, { device: about.device, number: about.number });
        for (const { key, to, sealed } of listOf(about.keys)) {
          if (to !== this.device.id || this.#keys.has(key)) continue;
          const opened = await openKey(this.device, this.id, { key, sealed });
          if (opened) this.#keys.set(key, opened);
        }
      }
    }

    const genuine = [...this.#packets.values()].filter((packet) => packet.state === 'genuine').map((p) => p.content);
    const last = new Map();
    for (const { about } of genuine) {
      for (const { device, last: number } of listOf(about.remove)) {
        if (known.has(device) && isCount(number)) last.set(device, Math.min(number, last.get(device) ?? Infinity));
      }
    }
    const chains = new Map([...known.keys()].map((id) => [id, chain(genuine.filter((c) => c.about.device === id))]));
    const usable = (id) => Math.min(chains.get(id).length, last.get(id) ?? Infinity);

    const added = new Set(starter && [starter]);
    for (const by of added) {
      for (const [id, { addedBy }] of known) {
        if (addedBy.some(({ device, number }) => device === by && number <= usable(by))) added.add(id);
      }
    }
    const used = new Map([...added].sort().map((id) => [id, chains.get(id).packets.slice(0, usable(id))]));
    this.#genuine = genuine;
    this.#chains = chains;
    this.#known = known;
    this.#used = used;
    this.removed = [...last.keys()].sort();
    this.members = [...used.keys()].filter((id) => !last.has(id));
    this.conflicting = [...known.keys()].filter((id) => chains.get(id).conflict).sort();
    this.names = {};
    this.#sent = new Set();
    const kept = new Map();
    for (const [id, packets] of used) {
      for (const { about, changes } of packets) {
        if (typeof about.name === 'string') this.names[id] = about.name;
        for (const change of changes) {
          this.#sent.add(change.hash);
          if (!(kept.get(change.id)?.hash <= change.hash)) kept.set(change.id, change);
        }
      }
    }
    this.changes = new Map([...kept].map(([id, { line }]) => [id, line]));
    this.missing = this.#missing();
    this.needsUpdate = [...this.#packets.values()].some((packet) => packet.newer);
  }

  #known = new Map();
  #chains = new Map();
  #used = new Map();
  #genuine = [];
  #sent = new Set();

  #refuse(hash) {
    this.#packets.delete(hash);
    this.refused += 1;
  }

  #startsThisBoard({ device, start }) {
    const card = readCard(start);
    return card?.id === device && isBase64(start.random, 16) && sha256(
      label('scope board v1'), base64(start.sign), base64(start.seal), base64(start.random),
    ).toString('hex') === this.id;
  }

  /** Members with packets that exist but haven't arrived: `{ id: how many are here }`. */
  #missing() {
    const mentioned = new Map();
    for (const member of this.members) {
      for (const { about } of this.#used.get(member)) {
        for (const [id, number] of Object.entries(about.seen ?? {})) {
          if (isCount(number)) mentioned.set(id, Math.max(number, mentioned.get(id) ?? 0));
        }
      }
    }
    return Object.fromEntries(this.members.flatMap((id) => {
      const { length, conflict, newest } = this.#chains.get(id);
      return !conflict && Math.max(newest, mentioned.get(id) ?? 0) > length ? [[id, length]] : [];
    }));
  }

  // Sending ----------------------------------------------------------------

  /** Not while some of its own packets are missing here, since it could use a number twice. */
  get canSend() {
    const { id } = this.device;
    if (!this.members.includes(id)) return false;
    const { conflict, newest, length } = this.#chains.get(id);
    return !conflict && newest <= length;
  }

  /**
   * Locks every change in `lines` that the other devices can't have yet.
   * Returns the new packets, which are also in `packets`.
   */
  async send(lines, { name } = {}) {
    if (!this.canSend) return [];
    const unsent = [...lines].map(changeIn).filter((change) =>
      change && !this.#sent.has(change.hash) && !STAYS_HERE.has(change.kind) && Buffer.byteLength(change.line) <= CHANGE_BYTES).map(({ line }) => line);
    const made = [];
    let key = unsent.length ? this.#cleanKey() : null;
    const handOver = this.#gaps();
    const news = {};
    if (unsent.length && !key) {
      key = this.#makeKey();
      news.make = [key];
      handOver.push(...this.members.map((to) => [key, to]));
    }
    if (handOver.length) made.push(await this.#add({ ...news, keys: await this.#seal(handOver) }));
    for (let start = 0; start < unsent.length;) {
      let end = start;
      for (let size = 0; end < unsent.length && (end === start || size < PACKET_BYTES); end += 1) {
        size += Buffer.byteLength(unsent[end]) + 1;
      }
      made.push(await this.#add({ name }, { lines: unsent.slice(start, end), key }));
      start = end;
    }
    return made;
  }

  /**
   * Lets another device in. Returns its welcome and the packet that tells the others.
   * For a member it only makes a new welcome, in case the first one got lost.
   */
  async add(card) {
    const device = readCard(card);
    if (!device) throw new Error('That isn’t a device.');
    this.#mustBeMember();
    const welcome = await welcomeTo(device, this.id, this.#keys.get(this.firstKey));
    if (this.members.includes(device.id)) return { packet: null, welcome };
    if (this.#known.has(device.id)) throw new Error('That device was already added once.');
    const keys = [...this.#keys.keys()].filter((key) => key !== this.firstKey).map((key) => [key, device]);
    const packet = await this.#add({ add: [{ sign: device.sign, seal: device.seal }], keys: await this.#seal(keys) });
    return { packet, welcome };
  }

  /** Shuts a device out and gives the others a new key. Null if it already is. */
  async remove(id) {
    this.#mustBeMember();
    if (this.removed.includes(id)) return null;
    if (!this.members.includes(id)) throw new Error('That device isn’t on this board.');
    const own = id === this.device.id;
    const last = this.#used.get(id).length + (own ? 1 : 0);
    const key = own ? null : this.#makeKey();
    const keys = own ? [] : this.members.filter((member) => member !== id).map((to) => [key, to]);
    return this.#add({ remove: [{ device: id, last }], ...(key && { make: [key] }), keys: await this.#seal(keys) });
  }

  #mustBeMember() {
    if (!this.canSend) throw new Error('This device isn’t on this board anymore.');
  }

  /** Who each key was given to, by these packets. A device that gives a key also has it. */
  #given(packets) {
    const given = new Map([[this.firstKey, new Set(this.#known.keys())]]);
    for (const { about } of packets) {
      for (const { key, to } of listOf(about.keys)) {
        if (!given.has(key)) given.set(key, new Set());
        given.get(key).add(about.device).add(to);
      }
    }
    return given;
  }

  /**
   * A key only members can have: one of them made it, and none of them gave it to anyone
   * who is out by now. What a removed device says about keys is never relied on, or it
   * could have changes locked with a key it knows.
   */
  #cleanKey() {
    const members = new Set(this.members);
    const made = new Set([this.firstKey, ...this.members.flatMap((id) => this.#used.get(id))
      .flatMap(({ about }) => (Array.isArray(about.make) ? about.make : []))]);
    const given = this.#given(this.#genuine.filter(({ about }) => members.has(about.device)));
    return [...given].filter(([key, who]) => made.has(key) && this.#keys.has(key) && [...who].every((id) => members.has(id)))
      .map(([key]) => key).sort()[0];
  }

  /** Keys that some member hasn't been given by another member. */
  #gaps() {
    const given = this.#given(this.members.flatMap((id) => this.#used.get(id)));
    return [...this.#keys.keys()].sort().flatMap((key) =>
      this.members.filter((id) => !given.get(key)?.has(id)).map((to) => [key, to]));
  }

  #makeKey() {
    const key = crypto.randomBytes(32);
    this.#keys.set(keyId(key), key);
    return keyId(key);
  }

  #seal(list) {
    return Promise.all(list.map(async ([key, to]) => {
      const device = typeof to === 'string' ? this.#known.get(to) : to;
      return { key, to: device.id, sealed: await sealKey(device, this.id, this.#keys.get(key)) };
    }));
  }

  async #add(news, { lines = [], key = this.firstKey } = {}) {
    const mine = this.#chains.get(this.device.id);
    const about = {
      device: this.device.id,
      number: (mine?.length ?? 0) + 1,
      previous: mine?.packets.at(-1)?.fingerprint ?? null,
      seen: Object.fromEntries([...this.#used].filter(([id, list]) => id !== this.device.id && list.length)
        .map(([id, list]) => [id, list.length])),
      ...news,
    };
    if (about.name) about.name = about.name.toWellFormed();
    const body = Buffer.from([JSON.stringify(about), ...lines].join('\n'));
    const packet = lock(body, { key: this.#keys.get(key), board: this.id, device: this.device });
    await this.receive([packet]);
    return packet;
  }
}

/** One device's packets in order, up to the first that is missing or conflicting. */
function chain(contents) {
  const byNumber = new Map();
  for (const content of contents) {
    const { number } = content.about;
    if (!byNumber.has(number)) byNumber.set(number, new Map());
    byNumber.get(number).set(content.fingerprint, content);
  }
  const packets = [];
  let conflict = false;
  for (let number = 1; byNumber.has(number); number += 1) {
    const [content, ...others] = byNumber.get(number).values();
    if (others.length || content.about.previous !== (packets.at(-1)?.fingerprint ?? null)) { conflict = true; break; }
    packets.push(content);
  }
  // Two packets with one number are a conflict even while an earlier one is missing.
  conflict ||= [...byNumber.values()].some((versions) => versions.size > 1);
  return { packets, length: packets.length, conflict, newest: Math.max(0, ...byNumber.keys()) };
}

// Handing over keys --------------------------------------------------------

export const keyInfo = (board, device) => Buffer.concat([label('scope key v1'), hex(board), hex(device)]);

async function sealKey(device, board, key) {
  const recipientPublicKey = await suite.kem.deserializePublicKey(bytes(base64(device.seal)));
  const { enc, ct } = await suite.seal(
    { recipientPublicKey, info: bytes(keyInfo(board, device.id)) }, bytes(key), bytes(hex(keyId(key))),
  );
  return Buffer.concat([Buffer.from(enc), Buffer.from(ct)]).toString('base64');
}

async function openKey(device, board, { key, sealed }) {
  if (!isHex(key, 16) || !isBase64(sealed, 113)) return null;
  try {
    const opened = await device.open(sealed, keyInfo(board, device.id), hex(key));
    return opened.length === 32 && keyId(opened) === key ? opened : null;
  } catch {
    return null;
  }
}

const welcomeTo = async (device, board, key) =>
  ({ board, key: keyId(key), sealed: await sealKey(device, board, key) });
