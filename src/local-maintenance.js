// Offline maintenance for machine-local, loose JSON logs. Never open a repo,
// backfill a partial log, migrate a cache, or infer a target from the cwd.
import Database from 'better-sqlite3';
import { createHash } from 'node:crypto';
import {
  closeSync, existsSync, fsyncSync, linkSync, lstatSync, mkdirSync, mkdtempSync,
  openSync, readFileSync, readdirSync, renameSync, rmdirSync, rmSync, unlinkSync, writeFileSync,
} from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { basename, dirname, join, relative } from 'node:path';
import { gzipSync, gunzipSync } from 'node:zlib';
import { getMeta, openDb, setMeta } from './db.js';
import { compareEvents, validateEvent } from './event-schema.js';
import { GUARD, PACK, publishEventFile, withEventPack } from './event-pack.js';
import { committedEvents } from './event-store.js';
import { revisionForEvents } from './protocol.js';
import { replayInto } from './replay.js';

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const eventName = /^([0-9A-HJKMNP-TV-Z]{26})(?: [2-9][0-9]*)?\.json$/;
function check(ok, reason) {
  if (!ok) throw new Error('Local maintenance refused: ' + reason);
}

function directory(path) {
  check(lstatSync(path).isDirectory() && !existsSync(join(path, '.git')), 'unsafe directory ' + path);
  return path;
}

function fileText(path) {
  check(lstatSync(path).isFile(), 'unexpected entry ' + path);
  const bytes = readFileSync(path);
  const text = bytes.toString('utf8');
  check(Buffer.from(text).equals(bytes), 'invalid UTF-8 in ' + path);
  return text;
}

// Only the old bridge's self-authored, two-minute session renewals. Keep
// both ends of every run, including either side of an expiry or transition.
function legacyRenewal(e) {
  const p = e.payload;
  return e.kind === 'agent.heartbeat' && p.status === 'online'
    && /^(codex|claude):session:[0-9a-f]{24}$/.test(p.agentId) && e.actor === p.agentId
    && Object.keys(e).every(k => ['id','ts','hlc','v','actor','kind','payload','baseRevision'].includes(k))
    && Object.keys(p).every(k => ['agentId','seenAt','expiresAt','status','metadata','capabilities'].includes(k))
    && Date.parse(p.expiresAt) - Date.parse(p.seenAt) === 120_000;
}

export function supersededRenewals(events) {
  const sessions = new Set();
  const previous = new Map();
  const remove = new Set();
  for (const event of events) {
    if (event.kind !== 'agent.register' && event.kind !== 'agent.heartbeat') continue;
    const { agentId, seenAt, capabilities, metadata } = event.payload;
    if (event.kind === 'agent.register') {
      const provider = agentId.startsWith('codex:') ? 'openai' : 'anthropic';
      if (event.actor === agentId && event.payload.provider === provider) sessions.add(agentId);
      else sessions.delete(agentId);
      previous.delete(agentId);
      continue;
    }
    const last = previous.get(agentId);
    if (!sessions.has(agentId) || !legacyRenewal(event)) {
      previous.delete(agentId);
      continue;
    }
    const state = JSON.stringify([event.v, capabilities, metadata]);
    const time = Date.parse(seenAt);
    const gap = time - last?.time;
    // Multiple runners could renew the same binding almost simultaneously,
    // committing in a different order from their clock reads. Within a run,
    // retire only interior samples with an equal or later replacement expiry.
    const sameRun = last?.state === state && gap >= -5_000 && gap < 120_000;
    const pending = sameRun ? last.pending : [];
    while (pending.length && pending.at(-1).time <= time) remove.add(pending.pop().id);
    if (sameRun) pending.push({ id: event.id, time });
    previous.set(agentId, { state, time, pending });
  }
  return remove;
}

function integrity(db) {
  check(db.pragma('integrity_check', { simple: true }) === 'ok'
    && !db.pragma('foreign_key_check').length, 'database integrity check failed');
}

// Two fresh databases have independent workspace clock values. All other
// fields (including IDs, times, ordinals, inline artifacts and leases) count.
function projection(events, key) {
  const dir = mkdtempSync(join(tmpdir(), 'scope-replay-'));
  let db;
  try {
    db = openDb(dir);
    replayInto(db, events);
    integrity(db);
    const boardKey = db.prepare('SELECT key FROM workspace').pluck().get();
    check(key == null || boardKey === key, 'replayed board key mismatch');
    const hash = createHash('sha256');
    const tables = db.prepare(`SELECT name FROM sqlite_schema WHERE type='table' AND
      (name IN ('workspace','tickets') OR name GLOB 'ticket_*' OR name GLOB 'agent_*') ORDER BY name`).pluck().all();
    for (const table of tables) {
      hash.update(table);
      for (const row of db.prepare(`SELECT * FROM "${table}" ORDER BY rowid`).iterate()) {
        if (table === 'workspace') { delete row.created_at; delete row.updated_at; }
        hash.update(JSON.stringify(row));
      }
    }
    return { key: boardKey, state: hash.digest('hex') };
  } finally {
    db?.close();
    rmSync(dir, { recursive: true, force: true });
  }
}

function loadHistory(dir) {
  const files = new Map();
  const events = [];
  for (const name of readdirSync(dir).sort()) {
    const match = eventName.exec(name);
    check(match, 'unexpected event file ' + name);
    const text = fileText(join(dir, name));
    const event = JSON.parse(text);
    validateEvent(event);
    check(event.id === match[1], 'event ID mismatch ' + name);
    events.push(event);
    files.set(name, text);
  }
  for (const [name, text] of files) {
    const canonical = eventName.exec(name)[1] + '.json';
    check(files.get(canonical) === text, 'ambiguous event ' + name);
  }
  check(events.filter(e => e.kind === 'workspace.init').length === 1, 'expected one workspace.init');
  check(committedEvents(events).length === events.length, 'incomplete transaction');
  return { files, events: events.sort(compareEvents) };
}

// Backups belong to the board selected by ID, never by display name. A
// separately quarantined duplicate directory requires an explicit basename.
function findCopies(root, board, duplicates, files) {
  const dirs = [];
  const backups = join(board, 'backups');
  if (existsSync(backups)) {
    for (const name of readdirSync(directory(backups))) {
      if (/^repo-events-\d+$/.test(name)) dirs.push(join(backups, name));
    }
  }
  for (const name of readdirSync(board)) {
    if (/^events\.backup-[a-zA-Z0-9_-]+$/.test(name)) dirs.push(join(board, name));
  }
  if (duplicates) {
    check(/^[a-zA-Z0-9_-]+-duplicate-events-[a-zA-Z0-9_-]+$/.test(duplicates), 'invalid duplicates folder');
    if (existsSync(join(root, duplicates))) dirs.push(join(root, duplicates));
  }
  const copies = [];
  const kept = [];
  for (const dir of dirs.sort()) {
    for (const name of readdirSync(directory(dir)).sort()) {
      const path = join(dir, name);
      const match = eventName.exec(name);
      const canonical = match && match[1] + '.json';
      if (!canonical || !files.has(canonical) || fileText(path) !== files.get(canonical)) {
        kept.push(relative(root, path));
      } else {
        copies.push([relative(root, path), canonical]);
      }
    }
  }
  return { copies, kept };
}

function syncPath(path) {
  const fd = openSync(path, 'r');
  try { fsyncSync(fd); } finally { closeSync(fd); }
}

function saveRecovery(root, id, plan, json) {
  const dir = join(root, 'maintenance-recovery');
  if (!existsSync(dir)) mkdirSync(dir, { mode: 0o700 });
  directory(dir);
  const path = join(dir, id + '-' + plan + '.json.gz');
  if (!existsSync(path)) {
    publishEventFile(dir, basename(path), gzipSync(json));
  }
  syncPath(dir);
  syncPath(root);
  check(lstatSync(path).isFile() && gunzipSync(readFileSync(path)).toString() === json, 'recovery verification failed');
  return path;
}

// Extraction is intentionally separate from installation. Recovery must
// never replace a live log or clobber events created since the snapshot.
export function extractLocalHistory(path, destination) {
  let snapshot;
  if (lstatSync(path).isDirectory()) {
    const names = readdirSync(path);
    check(names.length === 2 && names.includes(PACK) && names.includes(GUARD), 'expected a migration backup');
    const files = withEventPack(path, raw => Array.from(raw, ([id, text]) => [id + '.json', text]));
    snapshot = { files };
  } else {
    const json = gunzipSync(readFileSync(path)).toString('utf8');
    snapshot = JSON.parse(json);
    check(snapshot.version === 1 && /^ws_[0-9a-f]{20}$/.test(snapshot.id)
      && basename(path) === snapshot.id + '-' + sha(json) + '.json.gz', 'invalid recovery digest');
  }
  const { id, files } = snapshot;
  mkdirSync(destination, { mode: 0o700 });
  const dir = join(destination, 'events');
  mkdirSync(dir, { mode: 0o700 });
  for (const [name, text] of files) {
    check(typeof name === 'string' && eventName.test(name) && typeof text === 'string', 'invalid archive entry');
    writeFileSync(join(dir, name), text, { flag: 'wx', mode: 0o600 });
  }
  const restored = loadHistory(dir);
  sameHistory(dir, new Map(files), new Set());
  const revision = revisionForEvents(restored.events);
  const { key, state } = projection(restored.events, snapshot.key);
  if (id) check(revision === snapshot.revision && state === snapshot.state, 'restored log does not match');
  return { id, key, revision, state, eventCount: files.length, directory: dir };
}

// Move only exact candidates into a private directory on the same volume.
// Never replace the events directory: a later append must survive even if a
// writer does not take the SQLite lock. Undo failed moves without overwrites.
function retire(root, entries, verify) {
  if (!entries.length) return;
  const quarantine = mkdtempSync(join(root, '.scope-retiring-'));
  const moved = [];
  try {
    for (const [path, text] of entries) {
      const temp = join(quarantine, String(moved.length));
      renameSync(path, temp);
      moved.push([path, temp]);
      check(fileText(temp) === text, 'file changed during maintenance ' + path);
      if (process.env.SCOPE_EVENT_FAILPOINT === 'prune:retiring') throw new Error('interrupted during prune');
    }
    verify();
  } catch (error) {
    for (const [path, temp] of moved) {
      if (!existsSync(path)) { linkSync(temp, path); unlinkSync(temp); }
    }
    if (!readdirSync(quarantine).length) rmdirSync(quarantine);
    throw error;
  }
  for (const [, temp] of moved) unlinkSync(temp);
  rmdirSync(quarantine);
}

// Keep lock times short even on stores with tens of thousands of renewals.
// Each batch is independently replay-equivalent. An intervening writer stops
// the next batch, and a fresh plan can resume from that point.
function retireRenewals(db, root, dir, key, files, removed) {
  let count = files.size;
  const names = [...removed];
  const batchSize = 256;
  for (let offset = 0; offset < names.length; offset += batchSize) {
    const batch = names.slice(offset, offset + batchSize);
    db.transaction(() => {
      checkCache(db, key, count, true);
      const entries = batch.map(name => [join(dir, name), files.get(name)]);
      retire(root, entries, () => {
        syncPath(dir);
        count -= batch.length;
        setMeta(db, 'applied_event_count', count);
      });
    }).immediate();
    if (process.env.SCOPE_EVENT_FAILPOINT === 'prune:batch') throw new Error('interrupted after batch');
  }
}

function sameHistory(dir, files, removed) {
  const names = readdirSync(directory(dir));
  check(names.length === files.size - removed.size, 'event count changed, retry the dry run');
  for (const name of names) {
    check(!removed.has(name) && files.get(name) === fileText(join(dir, name)), 'history changed ' + name);
  }
}

function checkCache(db, key, count, renewals) {
  check(db.prepare('SELECT key FROM workspace').pluck().get() === key, 'cached board key mismatch');
  check(Number(getMeta(db, 'applied_event_count')) === count, 'cache out of date, check with scope doctor');
  if (renewals) {
    check(!db.prepare('SELECT 1 FROM agent_leases WHERE released_at IS NULL AND expires_at > ?')
      .get(new Date().toISOString()), 'active lease');
  }
}

export function pruneLocal(id, { key, duplicates, renewals = false, apply } = {}) {
  check(/^ws_[0-9a-f]{20}$/.test(id) && key, 'workspace ID and key required');
  const root = directory(join(homedir(), '.scope'));
  const board = directory(join(directory(join(root, 'workspaces')), id));
  const dir = directory(join(board, 'events'));
  const dbPath = join(board, 'scope.db');
  check(lstatSync(dbPath).isFile() && !existsSync(join(board, 'remote.json')), 'expected a local cache');
  const { files, events } = loadHistory(dir);
  const { copies, kept } = findCopies(root, board, duplicates, files);
  const drop = renewals ? supersededRenewals(events) : new Set();
  const retained = events.filter(e => !drop.has(e.id));
  const removed = new Set([...drop].map(id => id + '.json'));
  check(events.length - retained.length === removed.size, 'ambiguous renewal IDs');
  const db = new Database(dbPath, { fileMustExist: true, readonly: !apply || !drop.size, timeout: 0 });
  try {
    checkCache(db, key, events.length, drop.size);
    integrity(db);
    const revision = revisionForEvents(events);
    const after = revisionForEvents(retained);
    const { state } = projection(events, key);
    if (drop.size) check(state === projection(retained, key).state, 'replayed state differs');
    const json = JSON.stringify({ version: 1, id, key, revision, after, state, files: [...files], removed: [...removed], copies });
    const plan = sha(json);
    const report = {
      id, key, dryRun: !apply, plan, revision, after, state,
      beforeEvents: events.length, afterEvents: retained.length,
      renewals: removed.size, duplicates: copies.length, kept,
    };
    if (!apply) return report;
    check(apply === plan, 'plan changed, retry the dry run');
    if (!removed.size && !copies.length) return report;
    if (removed.size) db.transaction(() => checkCache(db, key, events.length, true)).immediate();
    report.recovery = saveRecovery(root, id, plan, json);

    // Recheck immutable bytes after the expensive replay and compression.
    // Backups are independent: never rewrite a board just to retire copies.
    sameHistory(dir, files, new Set());
    const redundant = copies.map(([path, name]) => [join(root, path), files.get(name)]);
    retire(root, redundant, () => sameHistory(dir, files, new Set()));
    for (const parent of new Set(redundant.map(([path]) => dirname(path)))) {
      if (!readdirSync(parent).length) rmdirSync(parent);
    }
    if (removed.size) retireRenewals(db, root, dir, key, files, removed);
    sameHistory(dir, files, removed);
    checkCache(db, key, retained.length, false);
    integrity(db);
    return report;
  } finally { db.close(); }
}
