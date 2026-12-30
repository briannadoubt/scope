/**
 * Event store — the append-only log on disk
 * (docs/event-log-format.md, SCP-108).
 *
 * New events land at `<resolved-events-dir>/<ulid>.json`. The resolved dir is
 * either machine-local storage (default) or `.scope/events` in git-events mode.
 * Local logs can also have an immutable baseline (event-pack.js).
 * Writes are atomic (tmp + link) so a concurrent reader or sync daemon never
 * sees a half-written event. Because filenames are globally-unique ULIDs, two
 * replicas appending concurrently never touch the same path — a merge is pure
 * union of files, with nothing to conflict on.
 */

import {
  closeSync,
  existsSync,
  fsyncSync,
  mkdirSync,
  openSync,
  readdirSync,
  readFileSync,
} from 'node:fs';
import { dirname, join, basename, resolve, sep } from 'node:path';
import { isDeepStrictEqual } from 'node:util';

import {
  UnsupportedEventVersionError,
  validateEvent,
  compareEvents,
  latestStamp,
  makeEvent,
  nextStamp,
} from './event-schema.js';
import { ulid } from './ulid.js';
import { workspaceEventsDir } from './workspace-storage.js';
import { GUARD, PACK, publishEventFile, withEventPack } from './event-pack.js';

export const EVENTS_DIR_NAME = 'events';

/** Reject an event id that can't be safely used as a filename (SCP-196). */
function fail_path(id) {
  throw new Error(`unsafe event id ${JSON.stringify(id)} (must be a bare ULID filename)`);
}

/** Absolute path to the authoritative events dir for a given .scope directory. */
export function eventsDir(scopeDir) {
  return workspaceEventsDir(scopeDir);
}

/**
 * Absolute path to the events dir for an open better-sqlite3 handle. The db and
 * event log live side-by-side in the resolved workspace data directory.
 */
export function eventsDirForDb(db) {
  return join(dirname(db.name), EVENTS_DIR_NAME);
}

function checkLooseCopy(path, packedText) {
  try {
    if (!readFileSync(path).equals(Buffer.from(packedText)))
      throw new Error('loose copy differs from packed event');
  } catch (error) {
    // A concurrent pack may already have retired this exact copy.
    if (error.code !== 'ENOENT') throw error;
  }
}

/**
 * Append one validated event to the log. Atomic: writes to a temp file then
 * links into place. Throws (via validateEvent) before writing anything if the
 * event is malformed, so a bad event never reaches disk.
 *
 * @param {string} dir - the events directory (from eventsDir / eventsDirForDb)
 * @param {object} event
 * @param {object} [options]
 * @param {boolean} [options.durable=true] - wait for the disk. Only a copy that can be
 *   fetched again, such as the hosted hub's replica, may turn this off.
 * @returns {object} the same event
 */
export function appendEvent(dir, event, { durable = true } = {}) {
  validateEvent(event);
  // Defense-in-depth (SCP-196): validateEvent already constrains id to a ULID,
  // but the id becomes a filename here, so refuse anything that isn't a bare
  // path segment and assert the resolved path stays inside `dir` — a belt to
  // the ULID-validation suspenders so a future validator gap can't traverse.
  if (basename(event.id) !== event.id) fail_path(event.id);
  if (!existsSync(dir)) mkdirSync(dir, { recursive: true });
  const name = `${event.id}.json`;
  const finalPath = join(dir, name);
  const root = resolve(dir) + sep;
  if (!resolve(finalPath).startsWith(root)) fail_path(event.id);
  const lookup = () => withEventPack(dir, packed => {
    const copy = packed?.get(event.id);
    const loose = existsSync(finalPath);
    if (copy == null && !loose) return null;
    if (copy != null && loose) checkLooseCopy(finalPath, copy);
    const existing = validateEvent(JSON.parse(copy ?? readFileSync(finalPath, 'utf8')));
    if (!isDeepStrictEqual(existing, event)) {
      throw new Error(`event id collision for ${event.id}: existing immutable event differs`);
    }
    return existing;
  });
  const existing = lookup();
  if (existing) return existing;
  try {
    publishEventFile(dir, name, JSON.stringify(event, null, 2), { durable });
  } catch (error) {
    if (error.code === 'EEXIST') {
      const concurrent = lookup();
      if (concurrent) return concurrent;
    }
    throw error;
  }
  if (!durable) return event;
  // Persist the directory entry as well as the file contents. Some filesystems
  // reject fsync on directories; the file is still atomically visible there.
  try {
    const dirFd = openSync(dir, 'r');
    try { fsyncSync(dirFd); } finally { closeSync(dirFd); }
  } catch {}
  return event;
}

/**
 * Durably publish several events as one committed unit. Each member lands
 * first with transaction metadata; the commit marker lands last. Readers
 * ignore transaction members until that marker and every declared member are
 * present, so a crash or partial sync can never expose half a batch.
 */
export function appendTransaction(dir, events, { actor = null, model = null } = {}) {
  if (!Array.isArray(events) || events.length < 2)
    throw new Error('appendTransaction requires at least two events');
  const transactionId = ulid();
  const members = events.map((event, index) => {
    const member = { ...event, transactionId, transactionIndex: index };
    validateEvent(member);
    return member;
  });
  for (const [index, member] of members.entries()) {
    appendEvent(dir, member);
    eventStoreFailpoint(`after-member:${index + 1}`);
  }
  const commit = makeEvent(
    'transaction.commit',
    { transactionId, eventIds: members.map((event) => event.id) },
    { actor: actor || members[0].actor, model: model || members[0].model, hlc: nextStamp(latestStamp(members)) }
  );
  eventStoreFailpoint('before-commit');
  appendEvent(dir, commit);
  eventStoreFailpoint('after-commit');
  return { transactionId, events: members, commit };
}

function eventStoreFailpoint(point) {
  if (process.env.SCOPE_EVENT_FAILPOINT === point) {
    throw new Error(`injected event-store failure at ${point}`);
  }
}

/** Keep legacy standalone events and only fully committed transaction groups. */
export function committedEvents(events) {
  const commits = new Map();
  const members = new Map();
  for (const event of events) {
    if (event.kind === 'transaction.commit') {
      commits.set(event.payload.transactionId, event);
    } else if (event.transactionId) {
      if (!members.has(event.transactionId)) members.set(event.transactionId, new Map());
      members.get(event.transactionId).set(event.id, event);
    }
  }
  const acceptedTransactions = new Set();
  for (const [transactionId, commit] of commits) {
    const group = members.get(transactionId);
    if (!group || group.size !== commit.payload.eventIds.length) continue;
    const ordered = commit.payload.eventIds.map((id) => group.get(id));
    if (ordered.some((event) => !event)) continue;
    if (ordered.some((event, index) => event.transactionIndex !== index)) continue;
    acceptedTransactions.add(transactionId);
  }
  return events.filter((event) => {
    if (event.kind === 'transaction.commit') return acceptedTransactions.has(event.payload.transactionId);
    if (!event.transactionId) return true;
    return acceptedTransactions.has(event.transactionId);
  });
}

/**
 * Is the log at `dir` authoritative — i.e. has it been fully initialized as the
 * source of truth? Signalled by the presence of a `workspace.init` event, which
 * a complete backfill (SCP-113) always writes first. This signal lives in the
 * log itself, so it survives deletion of the scope.db cache and travels with the
 * events via git/sync. A merely *partial* log (e.g. stray set_field events
 * appended before a backfill ran) is NOT authoritative — which is what stops
 * syncFromLog from rebuilding the db out of incomplete data (SCP-111).
 */
export function logHasInit(dir) {
  if (!existsSync(dir)) return false;
  return withEventPack(dir, packed => {
    if (packed) return true; // decode() requires a validated workspace.init.
    for (const name of readdirSync(dir)) {
      if (!name.endsWith('.json') || name.startsWith('.')) continue;
      try {
        if (JSON.parse(readFileSync(join(dir, name), 'utf8'))?.kind === 'workspace.init') return true;
      } catch {
        /* ignore unreadable loose file */
      }
    }
    return false;
  });
}

// Replay and diagnostics must agree, even during the interval between
// publishing a new representation and retiring byte-identical old copies.
function scanEvents(dir, { tolerant = false, diagnose = false } = {}) {
  return withEventPack(dir, packed => {
    const events = packed ? Array.from(packed.values(), text => JSON.parse(text)) : [];
    const issues = [];
    const tempFiles = [];
    let files = 0;
    for (const name of readdirSync(dir)) {
      if (name.startsWith('.') && name.endsWith('.tmp')) tempFiles.push(name);
      if (!name.endsWith('.json') || name.startsWith('.')) continue;
      files++;
      if (name === PACK || name === GUARD) continue;
      const copy = packed?.get(name.slice(0, -5));
      try {
        if (copy != null) {
          checkLooseCopy(join(dir, name), copy);
          continue;
        }
        const event = validateEvent(JSON.parse(readFileSync(join(dir, name), 'utf8')));
        if (packed?.has(event.id)) throw new Error('duplicate packed id under a different filename');
        events.push(event);
      } catch (error) {
        if (diagnose) issues.push({ file: name, error });
        else if (error instanceof UnsupportedEventVersionError) throw error;
        else if (!tolerant || copy != null) throw new Error(`Corrupt event file ${name}: ${error.message}`);
      }
    }
    // Match the original filename scan order before transaction filtering
    // and compareEvents(), including logs mixing legacy and HLC timestamps.
    if (packed) events.sort((a, b) => a.id < b.id ? -1 : a.id > b.id ? 1 : 0);
    return { events, files, tempFiles, issues, packedEvents: packed?.size ?? 0 };
  });
}

/** Read committed events in canonical order. Never skip a broken baseline
 * or a future event version, even for tolerant diagnostics. */
export function readAllEvents(dir, options = {}) {
  if (!existsSync(dir)) return [];
  const { events } = scanEvents(dir, { tolerant: options.tolerant });
  return committedEvents(events).sort(compareEvents);
}

/** Machine-readable integrity report used by `scope doctor`. */
export function inspectEventStore(dir) {
  const report = {
    directory: dir,
    files: 0,
    validFiles: 0,
    effectiveEvents: 0,
    committedTransactions: 0,
    incompleteTransactions: [],
    orphanTransactionEvents: [],
    tempFiles: [],
    corruptFiles: [],
    incompatibleFiles: [],
    ok: true,
  };
  if (!existsSync(dir)) return report;
  let scan;
  try {
    scan = scanEvents(dir, { diagnose: true });
  } catch (error) {
    // A damaged baseline invalidates the whole scan. Never project just the tail.
    const files = readdirSync(dir).filter(name => name.endsWith('.json') && !name.startsWith('.')).length;
    scan = { files, validFiles: 0, events: [], issues: [{ file: PACK, error }], tempFiles: [], packedEvents: 0 };
  }
  const { events, issues } = scan;
  report.files = scan.files;
  report.tempFiles = scan.tempFiles;
  report.validFiles = scan.validFiles ?? (scan.files - issues.length);
  report.packedEvents = scan.packedEvents;
  for (const { file, error } of issues) {
    const issue = { file, error: error.message };
    if (error instanceof UnsupportedEventVersionError) {
      report.incompatibleFiles.push({
        ...issue,
        version: error.version,
        supportedVersions: error.supportedVersions,
      });
    } else {
      report.corruptFiles.push(issue);
    }
  }
  const effective = committedEvents(events);
  report.effectiveEvents = effective.length;
  const effectiveIds = new Set(effective.map((event) => event.id));
  const commits = events.filter((event) => event.kind === 'transaction.commit');
  report.committedTransactions = commits.filter((event) => effectiveIds.has(event.id)).length;
  report.incompleteTransactions = commits
    .filter((event) => !effectiveIds.has(event.id))
    .map((event) => ({ transactionId: event.payload.transactionId, expected: event.payload.eventIds.length }));
  report.orphanTransactionEvents = events
    .filter((event) => event.transactionId && !effectiveIds.has(event.id))
    .map((event) => event.id);
  report.ok = report.corruptFiles.length === 0
    && report.incompatibleFiles.length === 0
    && report.incompleteTransactions.length === 0
    && report.orphanTransactionEvents.length === 0;
  return report;
}
