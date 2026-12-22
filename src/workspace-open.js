import { openDb, ensureScopeGitignore } from './db.js';
import { ensureEventLog } from './backfill.js';
import { syncFromLog } from './replay.js';
import { ScopeCliError } from './protocol.js';
import { onlineBoard } from './remote-config.js';

/**
 * Canonical "open a workspace for use" sequence — the single source of truth
 * shared by the CLI (`openOrDie`), the hub's workspace registry
 * (`WorkspaceManager.attach`), and the library facade (`openWorkspace`). Keeping
 * the orchestration here means the three front-ends can never drift on how a
 * workspace is brought up.
 *
 * The steps, in order:
 *   1. openDb              — open (and migrate) the SQLite cache.
 *   2. ensureScopeGitignore — write the `.scope/.gitignore` for the storage mode
 *                             (idempotent; existing workspaces get it on first use).
 *   3. ensureEventLog       — make the append-only log authoritative (backfill
 *                             from the db once if the log is empty/partial).
 *   4. syncFromLog          — rebuild the cache if the on-disk log is ahead
 *                             (e.g. after a git pull or a sibling process wrote).
 *
 * Callers that need to locate the directory first (find the nearest `.scope/`,
 * fail if missing, honor `SCOPE_DIR`, …) do that themselves and pass an
 * absolute path in — this function assumes the target directory is decided.
 *
 * A folder that uses an online board has no store of its own, so opening one is
 * refused. Otherwise a missed code path would quietly write to a local copy
 * nobody looks at.
 *
 * @param {string} scopeDir  Absolute path to the `.scope/` directory.
 * @returns {{ db: object, scopeDir: string }} The open db handle and the dir.
 */
export function openWorkspaceDb(scopeDir) {
  assertLocalBoard(scopeDir);
  const db = openDb(scopeDir);
  ensureScopeGitignore(scopeDir);
  ensureEventLog(db, scopeDir);
  syncFromLog(db, scopeDir);
  return { db, scopeDir };
}

export function assertLocalBoard(scopeDir) {
  const online = onlineBoard(scopeDir);
  if (!online) return;
  throw new ScopeCliError(`This folder uses an online board on ${online.url}, and that action only works on a board kept on this computer.`, { code: 'ONLINE_BOARD' });
}
