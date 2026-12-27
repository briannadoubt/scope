import crypto from 'node:crypto';
import { EventEmitter } from 'node:events';
import Database from 'better-sqlite3';
import express from 'express';

import { TokenBucketLimiter } from './quota/ratelimit.js';

/**
 * Where a board's devices leave locked packets for each other when they aren't
 * online together. `docs/mailbox.md` is the interface.
 *
 * It never has a key to open them. It knows a mailbox by a random id, and its devices
 * by the public keys they use on that one board. It logs nothing about requests, and
 * internet addresses stay in memory, only to slow down abuse.
 */

const MB = 1024 * 1024;
const PAGE_BYTES = 4 * MB;
const PACKET_BYTES = 2 * MB;
/** The smallest a locked packet can be. */
const PACKET_LEAST = 1024;
const PACKETS_AT_ONCE = 1000;
/** What a packet takes up besides its own bytes. */
const PACKET_EXTRA = 256;
const DEVICES = 100;
const DAY_MS = 86_400_000;
/** A mailbox nobody used for this long is emptied. Its devices fill it again if they come back. */
const UNUSED_MS = 180 * DAY_MS;
/** How far a device's clock may be off. It is told the right time, so it can try again. */
const CLOCK_MS = 5 * 60_000;
const WAIT_MS = 25_000;
/** Open waits: for all, and for one address. Mailboxes and meetings each have their own. */
const WAITS = 500;
const WAITS_EACH = 20;
const MEETING_MS = 5 * 60_000;
const MEETING_BYTES = 32 * 1024;
const MEETINGS = 1000;
const MEETINGS_EACH = 10;
const MEETINGS_BYTES = 16 * MB;
/** Requests being read: for all, for one address, and how long one may take. */
const READING = 48 * MB;
const READING_EACH = 12 * MB;
const READING_MS = 60_000;
/** How much one address may add in a day. */
const ADDED_EACH = 150 * MB;
const ADDRESSES = 20_000;

export const DEFAULT_LIMIT = 100 * MB;

const sha256 = (data) => crypto.createHash('sha256').update(data).digest();
const isId = (value) => typeof value === 'string' && /^[0-9a-f]{64}$/.test(value);
const decode = (value, max) => {
  if (typeof value !== 'string') return null;
  const data = Buffer.from(value, 'base64');
  return data.length && data.length <= max && data.toString('base64') === value ? data : null;
};

/** One home or phone usually has a whole /64 of IPv6 addresses, so those count as one. */
export function neighborhood(address = '') {
  const mapped = /^::ffff:(\d+\.\d+\.\d+\.\d+)$/i.exec(address);
  if (mapped) return mapped[1];
  if (!address.includes(':')) return address;
  const [start, end] = address.split('%')[0].toLowerCase().split('::');
  const [first, last] = [start, end].map((part) => (part ? part.split(':') : []));
  const groups = end === undefined ? first : [...first, ...Array(Math.max(0, 8 - first.length - last.length)).fill('0'), ...last];
  return `${groups.slice(0, 4).map((group) => group.replace(/^0+(?=.)/, '')).join(':')}::/64`;
}

/** Counts something open for each address, and in all. */
class Open {
  constructor(all, each) { Object.assign(this, { all, each, total: 0, by: new Map() }); }

  take(address, n = 1) {
    const mine = this.by.get(address) ?? 0;
    if (this.total + n > this.all || mine + n > this.each) return false;
    this.total += n;
    this.by.set(address, mine + n);
    return true;
  }

  give(address, n = 1) {
    this.total -= n;
    const left = (this.by.get(address) ?? 0) - n;
    if (left > 0) this.by.set(address, left); else this.by.delete(address);
  }
}

class Refused extends Error {
  constructor(status, code, more = {}) { super(code); Object.assign(this, { status, code, more }); }
}

/** What a device signs for each request: who it's for, when, and exactly what it asks. */
export const requestToSign = ({ host, time, method, path, body = '' }) => Buffer.from(
  ['scope mailbox v1', host.toLowerCase(), time, method, path, sha256(body).toString('hex')].join('\n'),
);

function deviceKey(value) {
  const point = decode(value, 65);
  if (point?.length !== 65 || point[0] !== 4) return null;
  try {
    return crypto.createPublicKey({
      format: 'jwk',
      key: {
        kty: 'EC', crv: 'P-256',
        x: point.subarray(1, 33).toString('base64url'), y: point.subarray(33).toString('base64url'),
      },
    });
  } catch { return null; }
}

// Storage ------------------------------------------------------------------

export class MailboxStore {
  constructor(file, { limit = DEFAULT_LIMIT, total = Infinity } = {}) {
    this.limit = limit;
    this.total = total;
    this.db = new Database(file);
    // Deleted packets are overwritten, not only forgotten.
    this.db.pragma('secure_delete = ON');
    // Before anything is written, or it has no effect and space is never given back.
    this.db.pragma('auto_vacuum = INCREMENTAL');
    this.db.pragma('journal_mode = WAL');
    this.db.exec(`
      CREATE TABLE IF NOT EXISTS mailboxes (
        id TEXT PRIMARY KEY, made TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'open',
        bytes INTEGER NOT NULL DEFAULT 0, last INTEGER NOT NULL DEFAULT 0, day INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS devices (
        mailbox TEXT NOT NULL, key TEXT NOT NULL, removed INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (mailbox, key)
      ) WITHOUT ROWID;
      CREATE TABLE IF NOT EXISTS packets (
        mailbox TEXT NOT NULL, number INTEGER NOT NULL, hash BLOB NOT NULL, data BLOB NOT NULL,
        UNIQUE (mailbox, number), UNIQUE (mailbox, hash)
      );
    `);
    this.used = this.db.prepare('SELECT coalesce(sum(bytes), 0) AS n FROM mailboxes').get().n;
    this.emptyUnused();
  }

  close() { this.db.close(); }

  /** The mailbox, if this device may use it. */
  open(id, key) {
    const box = this.db.prepare('SELECT * FROM mailboxes WHERE id = ?').get(id);
    if (!box) throw new Refused(404, 'no_mailbox');
    if (box.state === 'deleted') throw new Refused(410, 'mailbox_deleted');
    const device = this.db.prepare('SELECT removed FROM devices WHERE mailbox = ? AND key = ?').get(id, key);
    if (!device) throw new Refused(403, 'not_a_device');
    if (device.removed) throw new Refused(403, 'device_removed');
    if (box.state === 'emptied') throw new Refused(404, 'no_mailbox');
    return box;
  }

  /** Notes that a mailbox is in use, to the day. */
  touch(box, now = Date.now()) {
    const day = Math.floor(now / DAY_MS);
    if (box.day !== day) this.db.prepare('UPDATE mailboxes SET day = ? WHERE id = ?').run(day, box.id);
  }

  /** Remembers who was let in and who was shut out, so nobody else can take an emptied one over. */
  emptyUnused(now = Date.now()) {
    const unused = this.db.prepare("SELECT id FROM mailboxes WHERE state = 'open' AND day < ?").all(Math.floor((now - UNUSED_MS) / DAY_MS));
    for (const { id } of unused) this.clear(id, 'emptied');
    if (unused.length) this.giveBack();
  }

  create(id, device, keys) {
    const made = crypto.randomBytes(8).toString('hex');
    this.db.transaction(() => {
      const box = this.db.prepare('SELECT state FROM mailboxes WHERE id = ?').get(id);
      const isIn = () => this.db.prepare('SELECT 1 FROM devices WHERE mailbox = ? AND key = ? AND NOT removed').get(id, device);
      if (box && !(box.state === 'emptied' && isIn())) throw new Refused(409, 'mailbox_exists');
      if (this.used >= this.total) throw new Refused(507, 'server_full');
      this.db.prepare(`
        INSERT INTO mailboxes (id, made, day) VALUES (?, ?, ?)
        ON CONFLICT (id) DO UPDATE SET made = excluded.made, day = excluded.day, state = 'open'
      `).run(id, made, Math.floor(Date.now() / DAY_MS));
      this.devices(id, { add: keys, remove: [] });
    })();
    return made;
  }

  /** Removing always wins, so a device that hasn't heard yet can't let the removed one back in. */
  devices(id, { add, remove }) {
    this.db.transaction(() => {
      const join = this.db.prepare('INSERT INTO devices (mailbox, key) VALUES (?, ?) ON CONFLICT DO NOTHING');
      const leave = this.db.prepare(
        'INSERT INTO devices (mailbox, key, removed) VALUES (?, ?, 1) ON CONFLICT (mailbox, key) DO UPDATE SET removed = 1',
      );
      for (const key of add) join.run(id, key);
      for (const key of remove) leave.run(id, key);
      if (this.db.prepare('SELECT count(*) AS n FROM devices WHERE mailbox = ?').get(id).n > DEVICES) {
        throw new Refused(413, 'too_many_devices');
      }
    })();
  }

  add(id, packets) {
    const size = this.db.transaction(() => {
      const insert = this.db.prepare('INSERT INTO packets (mailbox, number, hash, data) VALUES (?, ?, ?, ?) ON CONFLICT (mailbox, hash) DO NOTHING');
      let { last } = this.db.prepare('SELECT last FROM mailboxes WHERE id = ?').get(id);
      let added = 0;
      for (const data of packets) {
        if (!insert.run(id, last + 1, sha256(data), data).changes) continue;
        last += 1;
        added += data.length + PACKET_EXTRA;
      }
      if (!added) return 0;
      const { bytes } = this.db.prepare('UPDATE mailboxes SET bytes = bytes + ?, last = ? WHERE id = ? RETURNING bytes').get(added, last, id);
      if (bytes > this.limit) throw new Refused(413, 'mailbox_full', { limit: this.limit });
      if (this.used + added > this.total) throw new Refused(507, 'server_full');
      return added;
    })();
    this.used += size;
    return size > 0;
  }

  list(id, after) {
    const packets = [];
    let next = after, size = 0, more = false;
    for (const row of this.db.prepare('SELECT number, data FROM packets WHERE mailbox = ? AND number > ? ORDER BY number').iterate(id, after)) {
      if (size && size + row.data.length > PAGE_BYTES) { more = true; break; }
      size += row.data.length;
      packets.push(row.data.toString('base64'));
      next = row.number;
    }
    return { packets, next, more };
  }

  /** Keeps only the id, so another device doesn't fill it again without knowing. */
  delete(id) {
    this.clear(id, 'deleted');
    this.giveBack();
  }

  clear(id, state) {
    this.used -= this.db.transaction(() => {
      const { bytes } = this.db.prepare('SELECT bytes FROM mailboxes WHERE id = ?').get(id);
      this.db.prepare('DELETE FROM packets WHERE mailbox = ?').run(id);
      if (state === 'deleted') this.db.prepare('DELETE FROM devices WHERE mailbox = ?').run(id);
      this.db.prepare('UPDATE mailboxes SET bytes = 0, last = 0, state = ? WHERE id = ?').run(state, id);
      return bytes;
    })();
  }

  giveBack() {
    this.db.pragma('incremental_vacuum');
    this.db.pragma('wal_checkpoint(TRUNCATE)');
  }
}

// Meetings -----------------------------------------------------------------

/**
 * A short-lived place where two devices that share a QR code leave each other locked
 * notes. Only in memory. All notes are kept, so a second answer to one code shows.
 */
class Meetings {
  constructor() {
    this.all = new Map();
    this.bytes = 0;
    this.open = new Open(MEETINGS, MEETINGS_EACH);
  }

  sweep() {
    for (const [id, { ends, notes, address }] of this.all) {
      // The oldest come first.
      if (ends > Date.now()) return;
      this.all.delete(id);
      this.open.give(address);
      this.bytes -= notes.reduce((sum, note) => sum + note.length, 0);
    }
  }

  add(id, note, address) {
    this.sweep();
    let meeting = this.all.get(id);
    if (this.bytes + note.length > MEETINGS_BYTES) throw new Refused(503, 'busy');
    if (!meeting) {
      if (!this.open.take(address)) throw new Refused(503, 'busy');
      meeting = { notes: [], ends: Date.now() + MEETING_MS, address };
      this.all.set(id, meeting);
    }
    if (meeting.notes.includes(note)) return;
    if (meeting.notes.length >= 6) throw new Refused(409, 'meeting_full');
    meeting.notes.push(note);
    this.bytes += note.length;
  }

  notes(id) { this.sweep(); return this.all.get(id)?.notes ?? []; }
}

// Service ------------------------------------------------------------------

/**
 * The mailbox as routes, to run by itself or inside a hub. Put it before anything that logs
 * or parses. `host` is the name devices know it by. Without it, a request signed for another
 * service could be passed on to this one.
 */
export function mailboxRouter(store, { address = (req) => req.ip, host } = {}) {
  const router = express.Router();
  const news = new EventEmitter().setMaxListeners(0);
  const meetings = new Meetings();
  const requests = new TokenBucketLimiter({ capacity: 300, refillPerSec: 10 });
  const creations = new TokenBucketLimiter({ capacity: 20, refillPerSec: 20 / 86_400, idleEvictMs: 0 });
  const added = new TokenBucketLimiter({ capacity: ADDED_EACH, refillPerSec: ADDED_EACH / 86_400, idleEvictMs: 0 });
  const reading = new Open(READING, READING_EACH);
  const waits = { boxes: new Open(WAITS, WAITS_EACH), meetings: new Open(WAITS, WAITS_EACH) };
  let [swept, emptied] = [Date.now(), Date.now()];

  const tidy = (now) => {
    if (now - swept < 60_000) return;
    swept = now;
    for (const limiter of [requests, creations, added]) limiter.sweep(now);
    if (now - emptied < DAY_MS) return;
    emptied = now;
    store.emptyUnused(now);
  };

  const limit = (limiter, req, cost = 1) => {
    // Forgetting whoever came first keeps this small, however many addresses there are.
    if (limiter.buckets.size >= ADDRESSES && !limiter.buckets.has(req.from)) limiter.reset(limiter.buckets.keys().next().value);
    const { allowed, retryAfterMs } = limiter.take(req.from, { now: Date.now(), cost });
    if (!allowed) throw new Refused(429, 'slow_down', { retryAfter: Math.ceil(retryAfterMs / 1000) });
  };

  /** Holds a request's body, but only so many at once, and none that takes forever. */
  const read = (most) => (req, _res, next) => {
    const parts = [];
    let [size, done] = [0, false];
    const finish = (error) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      req.off('data', data).off('end', end).off('close', gone).off('error', gone);
      reading.give(req.from, size);
      if (error) {
        // Whatever still comes is not worth waiting for.
        _res.set('Connection', 'close');
        req.resume();
        return next(error);
      }
      req.body = Buffer.concat(parts);
      next();
    };
    const data = (part) => {
      if (size + part.length > most) return finish(new Refused(413, 'too_big'));
      if (!reading.take(req.from, part.length)) return finish(new Refused(503, 'busy'));
      size += part.length;
      parts.push(part);
    };
    const end = () => finish();
    const gone = () => finish(new Refused(400, 'bad_request'));
    const timer = setTimeout(() => finish(new Refused(408, 'too_slow')), READING_MS);
    if (Number(req.get('content-length')) > most) return finish(new Refused(413, 'too_big'));
    req.on('data', data).on('end', end).on('close', gone).on('error', gone);
  };

  /** Turns away whoever has no business here before reading what they send. */
  const known = (mayBeNew) => (req, _res, next) => {
    const [scheme, key, time, signature] = (req.get('authorization') ?? '').split(' ');
    const publicKey = scheme === 'Scope-Device' && deviceKey(key);
    const signed = decode(signature, 64);
    if (!publicKey || signed?.length !== 64 || !/^\d{1,15}$/.test(time)) throw new Refused(401, 'sign_the_request');
    if (Math.abs(Date.now() - Number(time)) > CLOCK_MS) throw new Refused(401, 'wrong_clock');
    if (!mayBeNew) store.open(req.params.mailbox, key);
    req.device = { key, publicKey, time, signed };
    next();
  };

  /** The signature covers the whole request, so it can't be used for another. */
  const signed = (req, _res, next) => {
    const { key, publicKey, time, signed: signature } = req.device;
    const message = requestToSign({
      host: host ?? req.get('host') ?? '', time, method: req.method, path: req.originalUrl, body: req.body,
    });
    if (!crypto.verify('sha256', message, { key: publicKey, dsaEncoding: 'ieee-p1363' }, signature)) {
      throw new Refused(401, 'bad_signature');
    }
    // Again, since this may have changed while the rest came in.
    if (req.method !== 'PUT') store.touch(store.open(req.params.mailbox, key));
    next();
  };
  const byDevice = (most, { mayBeNew = false } = {}) => [known(mayBeNew), read(most), signed];

  const json = (req) => {
    try { const body = JSON.parse(req.body); if (body && typeof body === 'object') return body; } catch { /* below */ }
    throw new Refused(400, 'bad_request');
  };
  const keys = (value = []) => {
    if (!Array.isArray(value) || value.length > DEVICES || !value.every(deviceKey)) throw new Refused(400, 'bad_request');
    return value;
  };

  /** Answers when `ready` returns something, or with `otherwise` once the wait is over. */
  const answer = (req, res, open, topic, ready, otherwise) => {
    const now = ready();
    if (now || req.query.wait !== '1' || !open.take(req.from)) return res.json(now || otherwise());
    const finish = (send) => {
      clearTimeout(timer);
      news.off(topic, check);
      res.off('close', leave);
      open.give(req.from);
      if (send) { try { res.json(ready() || otherwise()); } catch (error) { fail(error, req, res); } }
    };
    const check = () => finish(true);
    const leave = () => finish(false);
    const timer = setTimeout(check, WAIT_MS);
    news.on(topic, check);
    res.on('close', leave);
  };

  const fail = (error, _req, res, _next) => {
    if (res.headersSent) return res.end();
    const status = error instanceof Refused ? error.status : error.status === 400 ? 400 : 500;
    // Never the address, id or contents.
    if (status === 500) process.stderr.write(`[mailbox] ${error.code ?? error.name}\n`);
    const code = error instanceof Refused ? error.code : { 400: 'bad_request', 500: 'server_error' }[status];
    if (error.more?.retryAfter) res.set('Retry-After', String(error.more.retryAfter));
    res.status(status).json({ error: code, time: Date.now(), ...(error.more?.limit && { limit: error.more.limit }) });
  };

  router.use((req, res, next) => {
    res.set({ 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' });
    req.from = neighborhood(address(req)) || 'unknown';
    tidy(Date.now());
    limit(requests, req);
    next();
  });

  router.get('/', (_req, res) => res.json({ service: 'scope-mailbox', version: 1, limit: store.limit }));

  router.param('mailbox', (_req, _res, next, id) => next(isId(id) ? undefined : new Refused(404, 'no_mailbox')));
  router.param('meeting', (_req, _res, next, id) => next(isId(id) ? undefined : new Refused(404, 'no_meeting')));

  router.put('/boxes/:mailbox', byDevice(32 * 1024, { mayBeNew: true }), (req, res) => {
    const device = req.device.key;
    const devices = keys(json(req).devices);
    if (!devices.includes(device)) throw new Refused(400, 'bad_request');
    limit(creations, req);
    res.status(201).json({ made: store.create(req.params.mailbox, device, devices) });
  });

  router.delete('/boxes/:mailbox', byDevice(0), (req, res) => {
    store.delete(req.params.mailbox);
    news.emit(req.params.mailbox);
    res.json({});
  });

  router.post('/boxes/:mailbox/devices', byDevice(64 * 1024), (req, res) => {
    const { add, remove } = json(req);
    store.devices(req.params.mailbox, { add: keys(add), remove: keys(remove) });
    news.emit(req.params.mailbox);
    res.json({});
  });

  router.post('/boxes/:mailbox/packets', byDevice(4 * MB), (req, res) => {
    const list = json(req).packets;
    if (!Array.isArray(list) || list.length > PACKETS_AT_ONCE) throw new Refused(400, 'bad_request');
    const packets = list.map((packet) => decode(packet, PAGE_BYTES));
    if (packets.some((packet) => !packet || packet.length < PACKET_LEAST)) throw new Refused(400, 'bad_request');
    if (packets.some((packet) => packet.length > PACKET_BYTES)) throw new Refused(413, 'packet_too_big');
    limit(added, req, packets.reduce((sum, packet) => sum + packet.length + PACKET_EXTRA, 0));
    if (store.add(req.params.mailbox, packets)) news.emit(req.params.mailbox);
    res.json({});
  });

  router.get('/boxes/:mailbox/packets', byDevice(0), (req, res) => {
    const device = req.device.key;
    const after = Number(req.query.after ?? 0);
    if (!Number.isSafeInteger(after) || after < 0) throw new Refused(400, 'bad_request');
    const list = () => {
      const { made } = store.open(req.params.mailbox, device);
      return { made, ...store.list(req.params.mailbox, after) };
    };
    answer(req, res, waits.boxes, req.params.mailbox, () => { const found = list(); return found.packets.length ? found : null; }, list);
  });

  // The id comes from the QR code's secret, so knowing it is the permission.
  router.post('/meetings/:meeting', read(64 * 1024), (req, res) => {
    const { note } = json(req);
    if (!decode(note, MEETING_BYTES)) throw new Refused(400, 'bad_request');
    meetings.add(req.params.meeting, note, req.from);
    news.emit(req.params.meeting);
    res.json({});
  });

  router.get('/meetings/:meeting', (req, res) => {
    const after = Number(req.query.after ?? 0);
    const list = () => ({ notes: meetings.notes(req.params.meeting) });
    answer(req, res, waits.meetings, req.params.meeting, () => { const found = list(); return found.notes.length > after ? found : null; }, list);
  });

  router.use((_req, _res, next) => next(new Refused(404, 'not_found')));
  router.use(fail);
  return router;
}

/** Runs a mailbox by itself. */
export function startMailbox({ file, port, host, limit, total, proxy = false, publicHost }) {
  const app = express();
  app.disable('x-powered-by');
  // Behind a proxy every request seems to come from the proxy itself.
  if (proxy) app.set('trust proxy', 1);
  const store = new MailboxStore(file, { limit, total });
  app.use(mailboxRouter(store, { host: publicHost }));
  return new Promise((resolve, reject) => {
    const server = app.listen(port, host, () => resolve(server));
    server.on('error', reject).on('close', () => store.close());
  });
}
