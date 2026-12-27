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
const DEVICES = 100;
/** How far a device's clock may be off. It is told the right time, so it can try again. */
const CLOCK_MS = 5 * 60_000;
const WAIT_MS = 25_000;
const WAITS = 100;
const WAITS_EACH = 10;
const MEETING_MS = 5 * 60_000;
const MEETING_BYTES = 32 * 1024;
const MEETINGS = 1000;

export const DEFAULT_LIMIT = 100 * MB;

const sha256 = (data) => crypto.createHash('sha256').update(data).digest();
const isId = (value) => typeof value === 'string' && /^[0-9a-f]{64}$/.test(value);
const decode = (value, max) => {
  if (typeof value !== 'string') return null;
  const data = Buffer.from(value, 'base64');
  return data.length && data.length <= max && data.toString('base64') === value ? data : null;
};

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
    this.db.pragma('journal_mode = WAL');
    this.db.pragma('auto_vacuum = INCREMENTAL');
    this.db.exec(`
      CREATE TABLE IF NOT EXISTS mailboxes (id TEXT PRIMARY KEY, bytes INTEGER NOT NULL, deleted INTEGER NOT NULL DEFAULT 0);
      CREATE TABLE IF NOT EXISTS devices (
        mailbox TEXT NOT NULL, key TEXT NOT NULL, removed INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (mailbox, key)
      ) WITHOUT ROWID;
      CREATE TABLE IF NOT EXISTS packets (
        number INTEGER PRIMARY KEY AUTOINCREMENT, mailbox TEXT NOT NULL, hash BLOB NOT NULL, data BLOB NOT NULL,
        UNIQUE (mailbox, hash)
      );
      CREATE INDEX IF NOT EXISTS packets_in_order ON packets (mailbox, number);
    `);
    this.used = this.db.prepare('SELECT coalesce(sum(bytes), 0) AS n FROM mailboxes').get().n;
  }

  close() { this.db.close(); }

  /** The mailbox, if this device may use it. */
  open(id, key) {
    const box = this.db.prepare('SELECT * FROM mailboxes WHERE id = ?').get(id);
    if (!box) throw new Refused(404, 'no_mailbox');
    if (box.deleted) throw new Refused(410, 'mailbox_deleted');
    const device = this.db.prepare('SELECT removed FROM devices WHERE mailbox = ? AND key = ?').get(id, key);
    if (!device) throw new Refused(403, 'not_a_device');
    if (device.removed) throw new Refused(403, 'device_removed');
    return box;
  }

  create(id, keys) {
    this.db.transaction(() => {
      if (this.db.prepare('SELECT 1 FROM mailboxes WHERE id = ?').get(id)) throw new Refused(409, 'mailbox_exists');
      if (this.used >= this.total) throw new Refused(507, 'server_full');
      this.db.prepare('INSERT INTO mailboxes (id, bytes) VALUES (?, 0)').run(id);
      this.devices(id, { add: keys, remove: [] });
    })();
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
      const insert = this.db.prepare('INSERT INTO packets (mailbox, hash, data) VALUES (?, ?, ?) ON CONFLICT DO NOTHING');
      let added = 0;
      for (const data of packets) if (insert.run(id, sha256(data), data).changes) added += data.length;
      if (!added) return 0;
      const { bytes } = this.db.prepare('UPDATE mailboxes SET bytes = bytes + ? WHERE id = ? RETURNING bytes').get(added, id);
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
    this.db.transaction(() => {
      const { bytes } = this.db.prepare('SELECT bytes FROM mailboxes WHERE id = ?').get(id);
      this.db.prepare('DELETE FROM packets WHERE mailbox = ?').run(id);
      this.db.prepare('DELETE FROM devices WHERE mailbox = ?').run(id);
      this.db.prepare('UPDATE mailboxes SET bytes = 0, deleted = 1 WHERE id = ?').run(id);
      this.used -= bytes;
    })();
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
  constructor() { this.all = new Map(); }

  sweep() {
    for (const [id, { ends }] of this.all) if (ends <= Date.now()) this.all.delete(id);
  }

  add(id, note) {
    this.sweep();
    let meeting = this.all.get(id);
    if (!meeting) {
      if (this.all.size >= MEETINGS) throw new Refused(503, 'busy');
      meeting = { notes: [], ends: Date.now() + MEETING_MS };
      this.all.set(id, meeting);
    }
    if (meeting.notes.includes(note)) return;
    if (meeting.notes.length >= 6) throw new Refused(409, 'meeting_full');
    meeting.notes.push(note);
  }

  notes(id) { this.sweep(); return this.all.get(id)?.notes ?? []; }
}

// Service ------------------------------------------------------------------

/** The mailbox as routes, to run by itself or inside a hub. Put it before anything that logs or parses. */
export function mailboxRouter(store, { address = (req) => req.ip } = {}) {
  const router = express.Router();
  const news = new EventEmitter().setMaxListeners(0);
  const meetings = new Meetings();
  const requests = new TokenBucketLimiter({ capacity: 300, refillPerSec: 10 });
  const creations = new TokenBucketLimiter({ capacity: 20, refillPerSec: 20 / 86_400, idleEvictMs: 0 });
  let waiting = 0;

  const limit = (limiter, req) => {
    const now = Date.now();
    if (limiter.buckets.size > 10_000) limiter.sweep(now);
    const { allowed, retryAfterMs } = limiter.take(address(req), { now });
    if (!allowed) throw new Refused(429, 'slow_down', { retryAfter: Math.ceil(retryAfterMs / 1000) });
  };

  /** Which device asks. The signature covers the whole request, so it can't be used for another. */
  const signer = (req) => {
    const [scheme, key, time, signature] = (req.get('authorization') ?? '').split(' ');
    const publicKey = scheme === 'Scope-Device' && deviceKey(key);
    const signed = decode(signature, 64);
    if (!publicKey || signed?.length !== 64 || !/^\d{1,15}$/.test(time)) throw new Refused(401, 'sign_the_request');
    const message = requestToSign({
      host: req.get('host') ?? '', time, method: req.method, path: req.originalUrl, body: req.body,
    });
    if (!crypto.verify('sha256', message, { key: publicKey, dsaEncoding: 'ieee-p1363' }, signed)) {
      throw new Refused(401, 'bad_signature');
    }
    if (Math.abs(Date.now() - Number(time)) > CLOCK_MS) throw new Refused(401, 'wrong_clock');
    return key;
  };

  const json = (req) => {
    try { const body = JSON.parse(req.body); if (body && typeof body === 'object') return body; } catch { /* below */ }
    throw new Refused(400, 'bad_request');
  };
  const keys = (value = []) => {
    if (!Array.isArray(value) || value.length > DEVICES || !value.every(deviceKey)) throw new Refused(400, 'bad_request');
    return value;
  };

  /** Answers when `ready` returns something, or with `otherwise` once the wait is over. */
  const answer = (req, res, topic, ready, otherwise) => {
    const now = ready();
    if (now || req.query.wait !== '1' || waiting >= WAITS || news.listenerCount(topic) >= WAITS_EACH) {
      return res.json(now || otherwise());
    }
    waiting += 1;
    const finish = (send) => {
      clearTimeout(timer);
      news.off(topic, check);
      res.off('close', leave);
      waiting -= 1;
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
    const status = error instanceof Refused ? error.status : error.status === 413 ? 413 : error.status === 400 ? 400 : 500;
    // Never the address, id or contents.
    if (status === 500) process.stderr.write(`[mailbox] ${error.code ?? error.name}\n`);
    const code = error instanceof Refused ? error.code : { 413: 'too_big', 400: 'bad_request', 500: 'server_error' }[status];
    if (error.more?.retryAfter) res.set('Retry-After', String(error.more.retryAfter));
    res.status(status).json({ error: code, time: Date.now(), ...(error.more?.limit && { limit: error.more.limit }) });
  };

  router.use((req, res, next) => {
    res.set({ 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' });
    limit(requests, req);
    next();
  });
  router.use(express.raw({ type: () => true, limit: 4 * MB, inflate: false }), (req, _res, next) => {
    if (!Buffer.isBuffer(req.body)) req.body = Buffer.alloc(0);
    next();
  });

  router.get('/', (_req, res) => res.json({ service: 'scope-mailbox', version: 1, limit: store.limit }));

  router.param('mailbox', (_req, _res, next, id) => next(isId(id) ? undefined : new Refused(404, 'no_mailbox')));
  router.param('meeting', (_req, _res, next, id) => next(isId(id) ? undefined : new Refused(404, 'no_meeting')));

  router.put('/boxes/:mailbox', (req, res) => {
    const device = signer(req);
    const devices = keys(json(req).devices);
    if (!devices.includes(device)) throw new Refused(400, 'bad_request');
    limit(creations, req);
    store.create(req.params.mailbox, devices);
    res.status(201).json({});
  });

  router.delete('/boxes/:mailbox', (req, res) => {
    store.open(req.params.mailbox, signer(req));
    store.delete(req.params.mailbox);
    news.emit(req.params.mailbox);
    res.json({});
  });

  router.post('/boxes/:mailbox/devices', (req, res) => {
    const device = signer(req);
    store.open(req.params.mailbox, device);
    const { add, remove } = json(req);
    store.devices(req.params.mailbox, { add: keys(add), remove: keys(remove) });
    news.emit(req.params.mailbox);
    res.json({});
  });

  router.post('/boxes/:mailbox/packets', (req, res) => {
    store.open(req.params.mailbox, signer(req));
    const list = json(req).packets;
    const packets = Array.isArray(list) ? list.map((packet) => decode(packet, PACKET_BYTES)) : [null];
    if (packets.some((packet) => !packet)) throw new Refused(400, 'bad_request');
    if (store.add(req.params.mailbox, packets)) news.emit(req.params.mailbox);
    res.json({});
  });

  router.get('/boxes/:mailbox/packets', (req, res) => {
    const device = signer(req);
    const after = Number(req.query.after ?? 0);
    if (!Number.isSafeInteger(after) || after < 0) throw new Refused(400, 'bad_request');
    const list = () => { store.open(req.params.mailbox, device); return store.list(req.params.mailbox, after); };
    answer(req, res, req.params.mailbox, () => { const found = list(); return found.packets.length ? found : null; }, list);
  });

  // The id comes from the QR code's secret, so knowing it is the permission.
  router.post('/meetings/:meeting', (req, res) => {
    const { note } = json(req);
    if (!decode(note, MEETING_BYTES)) throw new Refused(400, 'bad_request');
    meetings.add(req.params.meeting, note);
    news.emit(req.params.meeting);
    res.json({});
  });

  router.get('/meetings/:meeting', (req, res) => {
    const after = Number(req.query.after ?? 0);
    const list = () => ({ notes: meetings.notes(req.params.meeting) });
    answer(req, res, req.params.meeting, () => { const found = list(); return found.notes.length > after ? found : null; }, list);
  });

  router.use((_req, _res, next) => next(new Refused(404, 'not_found')));
  router.use(fail);
  return router;
}

/** Runs a mailbox by itself. */
export function startMailbox({ file, port, host, limit, total, proxy = false }) {
  const app = express();
  app.disable('x-powered-by');
  // Behind a proxy every request seems to come from the proxy itself.
  if (proxy) app.set('trust proxy', 1);
  const store = new MailboxStore(file, { limit, total });
  app.use(mailboxRouter(store));
  return new Promise((resolve, reject) => {
    const server = app.listen(port, host, () => resolve(server));
    server.on('error', reject).on('close', () => store.close());
  });
}
