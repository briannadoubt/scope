/**
 * Per-tenant replica workspaces (SCP-186) — the bridge that lets the ENTIRE
 * existing REST surface (repo.js handlers over SQLite) serve hosted tenants
 * without rewriting it against Postgres.
 *
 * ADR 0002's invariant is "the cloud node is just another replica": the
 * canonical store for a hosted project is its tenant-scoped Postgres event log
 * (src/pg/store.js), and replay is deterministic. So the hub keeps, for each
 * tenant it serves, a LOCAL replica workspace (.scope dir + SQLite cache) that
 * mirrors that log:
 *
 *   read path:   refresh() — pullEvents(since cursor) → append to the local
 *                log → syncFromLog re-replays → repo.js reads are current.
 *   write path:  mutate() (SCP-355) opens one Postgres transaction, takes the
 *                board's write lock, catches the replica up, runs the unchanged
 *                repo.js mutator, and saves the events it emitted. The caller
 *                answers the client only after that transaction commits.
 *
 * Because replay is deterministic and the event set converges (same union on
 * both sides), the replica's SQLite state and the PG cache are the same
 * projection — the replica is disposable and rebuildable at any time.
 *
 * Durability: Postgres is the only copy that counts. An event on disk that is
 * not in Postgres belongs to a write that failed and was never acknowledged, so
 * it is discarded rather than saved later on top of newer changes.
 */
import { mkdirSync, readFileSync, readdirSync, rmSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { homedir } from 'node:os';

import { openDb, setMeta } from '../db.js';
import { appendEvent, eventsDir } from '../event-store.js';
import { syncFromLog } from '../replay.js';
import { lockTenant, pullEvents, pullWithinTx, uploadWithinTx } from '../pg/store.js';
import { withTenant } from '../pg/rls.js';

/** Root directory holding one replica workspace per tenant. */
export function tenantReplicaRoot() {
  if (process.env.SCOPE_TENANT_DIR) return process.env.SCOPE_TENANT_DIR;
  // Beside the hub's own SCOPE_DIR (e.g. /data/.scope → /data/.scope-tenants)
  // so replicas land on the same persistent volume.
  if (process.env.SCOPE_DIR) return join(dirname(process.env.SCOPE_DIR), '.scope-tenants');
  return join(homedir(), '.scope-tenants');
}

/** tenantId → { db, scopeDir, cursor, lock } */
const replicas = new Map();

/** Serialize refresh/flush per tenant so overlapping requests can't interleave
 * a half-applied pull with a flush scan. (uploadEvents dedupes regardless —
 * this is about keeping the local log/cache transitions tidy.) */
function withLock(rep, fn) {
  const run = rep.lock.then(fn, fn);
  // Keep the chain alive regardless of individual outcomes.
  rep.lock = run.then(() => {}, () => {});
  return run;
}

/** Ids of event files on disk that Postgres does not have. */
function unsavedIds(rep) {
  return readdirSync(eventsDir(rep.scopeDir))
    .filter((name) => name.endsWith('.json') && !name.startsWith('.'))
    .map((name) => name.slice(0, -5))
    .filter((id) => !rep.pushed.has(id));
}

/** Drop events from a write that did not save, and rebuild the cache without them. */
function discardUnsaved(rep) {
  const ids = unsavedIds(rep);
  if (!ids.length) return;
  for (const id of ids) rmSync(join(eventsDir(rep.scopeDir), `${id}.json`), { force: true });
  // syncFromLog compares counts; force it, since a pull may have made them equal.
  setMeta(rep.db, 'applied_event_count', -1);
  syncFromLog(rep.db, rep.scopeDir);
}

/** Copy events newer than our cursor into the replica. `pull` fetches one page. */
async function catchUp(rep, pull) {
  let appended = 0;
  for (;;) {
    const page = await pull({ since: rep.cursor || null });
    for (const event of page.events) {
      appendEvent(eventsDir(rep.scopeDir), event, { durable: false });
      if (!rep.pushed.has(event.id)) appended += 1;
      rep.pushed.add(event.id);
    }
    if (page.cursor) rep.cursor = page.cursor;
    if (!page.more) break;
  }
  if (appended) syncFromLog(rep.db, rep.scopeDir);
}

/**
 * Get (or build) the local replica workspace for a tenant. First touch pulls
 * the full PG log and materializes the SQLite cache; later touches reuse it.
 * Files left damaged by a crash are thrown away and fetched again.
 */
export async function ensureReplica(pool, tenantId, { rebuilt = false } = {}) {
  let rep = replicas.get(tenantId);
  if (rep) return rep;

  const scopeDir = join(tenantReplicaRoot(), tenantId, '.scope');
  mkdirSync(join(scopeDir, 'events'), { recursive: true });
  const db = openDb(scopeDir);
  // `cursor` is the Postgres pull position (a server seq, SCP-226). `pushed` is
  // the set of event ids known to be in Postgres. They are different namespaces:
  // whether an event is saved is decided by id, never by comparing to the cursor.
  rep = { tenantId, scopeDir, db, cursor: '', pushed: new Set(), lock: Promise.resolve() };
  replicas.set(tenantId, rep);
  let pulling = false;
  try {
    await withLock(rep, async () => {
      await catchUp(rep, async (options) => {
        pulling = true;
        const page = await pullEvents(pool, tenantId, options);
        pulling = false;
        return page;
      });
      discardUnsaved(rep);
      syncFromLog(db, scopeDir);
    });
  } catch (error) {
    // Never serve a half-loaded board. If Postgres failed, the files are fine and
    // the next request retries. Otherwise the files are at fault.
    evictReplica(tenantId, { removeFiles: !pulling });
    if (!pulling && !rebuilt) return ensureReplica(pool, tenantId, { rebuilt: true });
    throw error;
  }
  return rep;
}

/** Bring the replica up to date before a read. */
export function refreshReplica(pool, rep) {
  return withLock(rep, () => catchUp(rep, (options) => pullEvents(pool, rep.tenantId, options)));
}

/**
 * Run one change against the board and save it (SCP-355).
 *
 * `fn` must be synchronous. If it throws, or the save fails, nothing is kept and
 * the error is rethrown. When this resolves, the change is committed in Postgres
 * and visible to every hub process.
 *
 * @returns {Promise<{ value: any, saved: number, cursor: string }>}
 */
export function mutateReplica(pool, rep, fn) {
  return withLock(rep, async () => {
    try {
      const result = await withTenant(pool, rep.tenantId, async (client) => {
        await lockTenant(client, rep.tenantId);
        await catchUp(rep, (options) => pullWithinTx(client, rep.tenantId, options));
        const value = fn(rep);
        if (typeof value?.then === 'function') throw new Error('mutateReplica: fn must be synchronous');
        const events = unsavedIds(rep)
          .map((id) => JSON.parse(readFileSync(join(eventsDir(rep.scopeDir), `${id}.json`), 'utf8')));
        const upload = events.length ? await uploadWithinTx(client, rep.tenantId, events) : null;
        return { value, events, cursor: upload?.cursor };
      });
      for (const event of result.events) rep.pushed.add(event.id);
      if (result.cursor) rep.cursor = result.cursor;
      return { value: result.value, saved: result.events.length, cursor: rep.cursor };
    } catch (error) {
      discardUnsaved(rep);
      throw error;
    }
  });
}

/** Drop a tenant's in-memory replica (tests / project deletion). */
export function evictReplica(tenantId, { removeFiles = false } = {}) {
  const rep = replicas.get(tenantId);
  if (!rep) return;
  try { rep.db.close(); } catch {}
  replicas.delete(tenantId);
  if (removeFiles) {
    try { rmSync(dirname(rep.scopeDir), { recursive: true, force: true }); } catch {}
  }
}

/** Close every replica (server shutdown). */
export function closeAllReplicas() {
  for (const id of [...replicas.keys()]) evictReplica(id);
}

export const _internals = { replicas };
