/**
 * Optional immutable local baseline. Either representation is sufficient during
 * conversion: publish and verify the replacement first, then retire only copies
 * whose bytes still agree. No live directory swap, watermark or cache rewrite.
 */
import Database from 'better-sqlite3';
import { createHash, randomUUID } from 'node:crypto';
import {
  closeSync, fsyncSync, linkSync, lstatSync, mkdirSync, openSync, readFileSync, readdirSync,
  renameSync, unlinkSync, writeFileSync,
} from 'node:fs';
import { dirname, join } from 'node:path';
import { gzipSync, gunzipSync } from 'node:zlib';
import { validateEvent } from './event-schema.js';

// Both files are visible to old readers. The init hint prevents their destructive
// legacy backfill, then the unsupported v makes even tolerant replay fail closed.
// Neither of these storage headers is an event or travels over event sync.
export const PACK = 'scope-pack.json';
export const GUARD = 'scope-pack-required.json';
const header = { v: Number.MAX_SAFE_INTEGER, kind: 'workspace.init', scopePack: 1 };
const guard = JSON.stringify({ ...header, requires: PACK });
const digest = data => createHash('sha256').update(data).digest('hex');

function fileStamp(path) {
  const stat = lstatSync(path, { bigint: true, throwIfNoEntry: false });
  if (!stat) return '';
  if (!stat.isFile()) throw new Error(`Expected a regular file: ${path}`);
  return `${stat.dev}:${stat.ino}:${stat.size}:${stat.ctimeNs}`;
}

function generation(dir) {
  const pack = fileStamp(join(dir, PACK));
  const guard = fileStamp(join(dir, GUARD));
  return { pack, guard, key: `${pack}/${guard}` };
}

function encode(raw) {
  const data = gzipSync(JSON.stringify([...raw.values()])).toString('base64');
  return JSON.stringify({ ...header, sha256: digest(data), data });
}

function decode(path) {
  const pack = JSON.parse(readFileSync(path, 'utf8'));
  if (pack.v !== header.v || pack.kind !== header.kind || pack.scopePack !== header.scopePack
      || typeof pack.data !== 'string' || pack.sha256 !== digest(pack.data)) {
    throw new Error('Invalid Scope event pack header or checksum');
  }
  const rows = JSON.parse(gunzipSync(Buffer.from(pack.data, 'base64')).toString('utf8'));
  if (!Array.isArray(rows)) throw new Error('Invalid Scope event pack records');
  const raw = new Map();
  let initialized = false;
  for (const text of rows) {
    if (typeof text !== 'string') throw new Error('Invalid Scope event pack entry');
    const event = validateEvent(JSON.parse(text));
    if (raw.has(event.id)) throw new Error(`Duplicate packed event ${event.id}`);
    raw.set(event.id, text);
    if (event.kind === 'workspace.init') initialized = true;
  }
  if (!initialized) throw new Error('Scope event pack has no workspace.init');
  return raw;
}

// A sync pull can echo thousands of already-packed events. Index one generation
// by id so checking each append does not decompress the entire log each time.
let lastPack;
export function withEventPack(dir, read) {
  for (let attempt = 0; attempt < 3; attempt++) {
    const stamp = generation(dir);
    try {
      let raw;
      if (stamp.pack || stamp.guard) {
        if (lastPack?.dir !== dir || lastPack.key !== stamp.key) {
          if (stamp.guard && readFileSync(join(dir, GUARD), 'utf8') !== guard)
            throw new Error('Invalid Scope event pack guard');
          if (!stamp.pack) throw new Error('Required Scope event pack is missing');
          lastPack = { dir, key: stamp.key, raw: decode(join(dir, PACK)) };
        }
        raw = lastPack.raw;
      }
      const result = read(raw);
      if (stamp.key === generation(dir).key) return result;
    } catch (error) {
      if (stamp.key === generation(dir).key) throw error;
    }
  }
  throw new Error('Scope event pack changed during read. Retry when maintenance finishes.');
}

// Publish without replacing an immutable loose event. Only the baseline itself
// can be replaced, under the exclusive maintenance transaction below.
export function publishEventFile(dir, name, data, { replaceWithPack, durable = true } = {}) {
  const path = join(dir, name);
  const tmp = join(dir, `.${name}.${randomUUID()}.tmp`);
  const fd = openSync(tmp, 'wx', 0o600);
  try {
    try {
      writeFileSync(fd, data);
      if (durable) fsyncSync(fd);
    } finally { closeSync(fd); }
    if (replaceWithPack) {
      verifyPack(tmp, replaceWithPack);
      renameSync(tmp, path);
      return;
    }
    linkSync(tmp, path);
  } finally {
    try { unlinkSync(tmp); } catch (error) { if (error.code !== 'ENOENT') throw error; }
  }
}

function verifyPack(path, expected) {
  const published = decode(path);
  if (published.size !== expected.size) throw new Error('Scope pack size mismatch');
  for (const [id, text] of expected) {
    if (published.get(id) !== text) throw new Error(`Packed event differs: ${id}`);
  }
}

function syncDir(dir) {
  const fd = openSync(dir, 'r');
  try { fsyncSync(fd); } finally { closeSync(fd); }
}

function failpoint(point) {
  if (process.env.SCOPE_EVENT_FAILPOINT === point)
    throw new Error(`injected event-store failure at ${point}`);
}

function verifyLoose(dir, id, expected) {
  const path = join(dir, `${id}.json`);
  if (!fileStamp(path) || !readFileSync(path).equals(Buffer.from(expected)))
    throw new Error(`Loose event changed: ${id}`);
}

function conversionInput(directory) {
  const raw = new Map(withEventPack(directory, packed => packed));
  const packedEvents = raw.size;
  const loose = [];
  const names = readdirSync(directory);
  let initialized = !!packedEvents;
  for (const name of names) {
    if (name === PACK || name === GUARD || name.startsWith('.') || !name.endsWith('.json')) continue;
    const path = join(directory, name);
    if (!fileStamp(path)) throw new Error(`Missing loose event ${name}`);
    const bytes = readFileSync(path);
    const text = bytes.toString('utf8');
    const { id, kind } = validateEvent(JSON.parse(text));
    if (name !== `${id}.json` || !bytes.equals(Buffer.from(text)))
      throw new Error(`Cannot losslessly pack ${name}`);
    if (raw.has(id) && raw.get(id) !== text) throw new Error(`Immutable event differs: ${id}`);
    if (kind === 'workspace.init') initialized = true;
    raw.set(id, text);
    loose.push(id);
  }
  if (!initialized) throw new Error('Cannot convert an event log without workspace.init');
  return { raw, packedEvents, loose, names };
}

function publishBaseline(directory, raw, next, names) {
  if (next) publishEventFile(directory, PACK, next, { replaceWithPack: raw });
  if (!names.includes(GUARD)) publishEventFile(directory, GUARD, guard);
  syncDir(directory);
  verifyPack(join(directory, PACK), raw);
  if (readFileSync(join(directory, GUARD), 'utf8') !== guard)
    throw new Error('Published Scope pack verification failed');
}

// The backup has no live readers. Keep the newly migrated board loose for
// compatibility and write the recovery copy directly as one verified pack.
export function backupLooseEvents(source, backup) {
  const { raw, packedEvents, loose, names } = conversionInput(source);
  if (packedEvents || names.length !== loose.length)
    throw new Error('Expected only loose event files for migration. Check for active writers.');
  mkdirSync(backup, { mode: 0o700 });
  publishBaseline(backup, raw, encode(raw), []);
  syncDir(dirname(backup));
  return raw;
}

function convert(directory, action, dryRun) {
  const { raw, packedEvents, loose, names } = conversionInput(directory);
  const packing = action === 'pack';
  const next = packing && packedEvents !== raw.size ? encode(raw) : null;
  const result = {
    action, mode: 'local', directory, dryRun, eventCount: raw.size,
    packedEvents, looseEvents: loose.length,
    beforeFiles: loose.length + Number(names.includes(PACK)) + Number(names.includes(GUARD)),
    afterFiles: packing ? 2 : raw.size,
    afterPayloadBytes: packing
      ? (next?.length ?? readFileSync(join(directory, PACK)).length) + guard.length
      : [...raw.values()].reduce((size, text) => size + Buffer.byteLength(text), 0),
  };
  if (dryRun) return result;
  if (packing) {
    publishBaseline(directory, raw, next, names);
    failpoint('pack:published');
    for (const id of loose) {
      verifyLoose(directory, id, raw.get(id));
      unlinkSync(join(directory, `${id}.json`));
      failpoint('pack:retiring');
    }
    syncDir(directory);
  } else if (packedEvents) {
    const existing = new Set(loose);
    for (const [id, text] of raw) {
      if (!existing.has(id)) publishEventFile(directory, `${id}.json`, text);
      failpoint('unpack:restoring');
    }
    syncDir(directory);
    for (const [id, text] of raw) verifyLoose(directory, id, text);
    if (names.includes(GUARD)) unlinkSync(join(directory, GUARD));
    syncDir(directory);
    failpoint('unpack:verified');
    unlinkSync(join(directory, PACK));
    syncDir(directory);
  }
  return result;
}

export function convertLocalLog(directory, cachePath, action, { dryRun = true } = {}) {
  if (dryRun !== false) return convert(directory, action, true);
  // Use the same writer lock as repo mutations, without changing the cache.
  // SQLite releases it even on process death. Concurrent file-only sync appends
  // have new ids outside our snapshot and are never removed.
  fileStamp(cachePath);
  const db = new Database(cachePath, { timeout: 0 });
  try {
    return db.transaction(() => convert(directory, action, false)).immediate();
  } finally { db.close(); }
}
