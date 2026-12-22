/**
 * Choosing where a folder's board lives (SCP-359, SCP-360): point the folder at an
 * online board, move a local board online, or bring an online board back.
 *
 * A move copies first and switches last. The switch is one small file,
 * .scope/remote.json, so stopping at any point before it leaves the old board in
 * use and complete.
 */
import { cpSync, existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { join } from 'node:path';
import { isDeepStrictEqual } from 'node:util';

import { ensureScopeGitignore, openDb } from './db.js';
import { appendEvent, committedEvents, eventsDir, inspectEventStore, readAllEvents } from './event-store.js';
import { callHubTool } from './mcp/hub-client.js';
import { getOperation } from './operations.js';
import { ScopeCliError } from './protocol.js';
import {
  onlineBoard, readCredential, readRemoteConfig, remoteConfigPath, writeCredential, writeRemoteConfig, clearRemoteConfig,
} from './remote-config.js';
import { replayInto } from './replay.js';
import { getWorkspace, listTickets } from './repo.js';
import { syncWithRemote } from './sync-client.js';
import { openWorkspaceDb } from './workspace-open.js';
import { ensureWorkspaceStorageConfig, workspaceConfigPath } from './workspace-storage.js';

const BATCH_BYTES = 2 * 1024 * 1024;
const BATCH_EVENTS = 1000;
const fail = (message, code, extra = {}) => { throw new ScopeCliError(message, { code, ...extra }); };
const bytesOf = (events) => events.reduce((total, event) => total + Buffer.byteLength(JSON.stringify(event)), 0);

function credential(url, token) {
  return token || readCredential(url)
    || fail(`Not signed in to ${url}. Run: scope auth login --remote ${url}`, 'UNAUTHORIZED');
}

async function hub(url, token, path, { method = 'GET', body } = {}) {
  let res;
  try {
    res = await fetch(`${url}${path}`, {
      method,
      headers: { Authorization: `Bearer ${token}`, ...(body ? { 'Content-Type': 'application/json' } : {}) },
      body: body ? JSON.stringify(body) : undefined,
      signal: AbortSignal.timeout(120_000),
    });
  } catch (error) {
    return fail(`Could not reach ${url}: ${error.cause?.message ?? error.message}`, 'HUB_UNREACHABLE', { retryable: true });
  }
  const reply = await res.json().catch(() => null);
  if (res.ok && reply) return reply;
  if (res.status === 401) fail(`Your sign-in to ${url} is no longer valid. Run: scope auth login --remote ${url}`, 'UNAUTHORIZED');
  return fail(`${url} answered HTTP ${res.status}: ${reply?.error ?? 'this hub may be too old for moving boards'}`, reply?.code ?? 'HUB_ERROR', {
    retryable: res.status === 429 || res.status >= 500,
  });
}

/* --------------------------- use an online board -------------------------- */

/** Make a folder use an online board that exists, or a new one. */
export async function connectOnline({ scopeDir, url, token, project, create }) {
  if (existsSync(scopeDir) && !onlineBoard(scopeDir) && hasLocalTickets(scopeDir)) {
    fail('This folder already has a board on this computer. To put that board online, run: scope move online', 'LOCAL_BOARD_EXISTS');
  }
  const target = { url, token: credential(url, token) };
  let board;
  if (create) {
    const input = { name: create.name, ...(create.key ? { key: create.key.toUpperCase() } : {}) };
    ({ data: board } = await callHubTool(target, 'scope_board_create', input, { once: true }));
    if (create.description) {
      await callHubTool(target, 'scope_workspace_set', { board: board.id, description: create.description }, { write: true });
    }
  } else {
    const { data: boards } = await callHubTool(target, 'scope_boards');
    const matches = project ? boards.filter((item) => item.id === project || item.key.toUpperCase() === project.toUpperCase()) : boards;
    if (matches.length !== 1) {
      const choices = (matches.length ? matches : boards).map((item) => `${item.key} "${item.name}" (${item.id})`).join(', ');
      fail(!boards.length ? 'You have no online boards yet. Create one with: scope connect --online --new "Board name"'
        : `${project ? (matches.length ? `More than one board has the key ${project}` : `No online board matches ${project}`) : 'Say which board to use with --project'}. Your boards: ${choices}`, 'BOARD_REQUIRED');
    }
    [board] = matches;
  }
  mkdirSync(scopeDir, { recursive: true });
  ensureScopeGitignore(scopeDir);
  writeRemoteConfig(scopeDir, { url, project: board.id, mode: 'online' });
  if (token) writeCredential(url, token);
  return { url, project: board.id, key: board.key, name: board.name, kind: 'online' };
}

function hasLocalTickets(scopeDir) {
  if (!existsSync(workspaceConfigPath(scopeDir)) && !existsSync(eventsDir(scopeDir)) && !existsSync(join(scopeDir, 'scope.db'))) return false;
  const { db } = openWorkspaceDb(scopeDir);
  try { return listTickets(db).length > 0; } finally { db.close(); }
}

/* ---------------------------------- moves --------------------------------- */

/** Every event on an online board. */
async function pullAll(target, project) {
  const events = [];
  for (let since = ''; ;) {
    const page = await hub(target.url, target.token, `/api/sync/pull?project=${encodeURIComponent(project)}&since=${encodeURIComponent(since)}`);
    events.push(...page.events);
    if (!page.more) return committedEvents(events);
    since = page.cursor;
  }
}

/** Throw unless every event in `wanted` is in `found`, unchanged. */
function assertSameEvents(wanted, found, where) {
  const byId = new Map(found.map((event) => [event.id, event]));
  const wrong = wanted.filter((event) => !isDeepStrictEqual(event, byId.get(event.id)));
  if (wrong.length) fail(`${wrong.length} of ${wanted.length} events do not match ${where}, starting with ${wrong[0].id}`, 'VERIFY_FAILED');
}

/**
 * Throw unless the hub shows the board these events describe: its details and
 * every ticket. The events are replayed from scratch, because scope.db can differ
 * from them by a millisecond on tickets created on this computer.
 */
async function assertSameBoard(target, project, events) {
  const dir = mkdtempSync(join(tmpdir(), 'scope-verify-'));
  let here;
  try {
    const db = openDb(dir);
    try {
      replayInto(db, events);
      here = JSON.parse(JSON.stringify(getOperation('workspace_show').run({ db }, {})));
    } finally { db.close(); }
  } finally { rmSync(dir, { recursive: true, force: true }); }
  const { data: there } = await callHubTool(target, 'scope_workspace_show', { board: project, full: true });
  const byId = (rows) => new Map(rows.map((row) => [row.id, row]));
  const [mine, theirs] = [byId(here.tickets), byId(there.tickets)];
  const wrong = [...new Set([...mine.keys(), ...theirs.keys()])].filter((id) => !isDeepStrictEqual(mine.get(id), theirs.get(id)));
  for (const field of ['key', 'name', 'description', 'overview', 'columns']) if (!isDeepStrictEqual(here[field], there[field])) wrong.push(`board ${field}`);
  if (wrong.length) fail(`The copy does not look the same: ${wrong.slice(0, 5).join(', ')}`, 'VERIFY_FAILED');
}

function backup(scopeDir, key) {
  const dir = join(homedir(), '.scope', 'backups', `${key}-${new Date().toISOString().replace(/[:.]/g, '-')}`);
  mkdirSync(dir, { recursive: true, mode: 0o700 });
  const source = eventsDir(scopeDir);
  cpSync(source, join(dir, 'events'), { recursive: true });
  for (const path of [workspaceConfigPath(scopeDir), remoteConfigPath(scopeDir)]) {
    if (existsSync(path)) cpSync(path, join(dir, path.split('/').pop()));
  }
  const copied = readAllEvents(join(dir, 'events'));
  assertSameEvents(readAllEvents(source), copied, 'the backup');
  writeFileSync(join(dir, 'README.txt'), `Scope board ${key}, ${copied.length} events, copied from ${source}\nTo use it again, copy events/ back there and remove "mode" from remote.json.\n`);
  return dir;
}

export async function moveOnline({ db, scopeDir, url, token, name, dryRun }) {
  const target = { url, token: credential(url, token) };
  const store = inspectEventStore(eventsDir(scopeDir));
  if (!store.ok) fail('This board\'s event log has problems. Run `scope doctor` first.', 'UNHEALTHY');
  const { key, name: currentName } = getWorkspace(db);
  let events = readAllEvents(eventsDir(scopeDir));
  const report = () => ({ to: 'online', url, key, tickets: listTickets(db).length, events: events.length, bytes: bytesOf(events) });

  // A folder already set up for two-way sync has an online board. Use that one.
  const linked = readRemoteConfig(scopeDir);
  if (linked?.project && linked.url === url) {
    if (dryRun) return { ...report(), project: linked.project, dryRun: true };
    const saved = backup(scopeDir, key);
    for (let settled = false; !settled;) {
      await syncWithRemote(db, scopeDir, { remote: url, remoteWorkspace: linked.project, token: target.token });
      events = readAllEvents(eventsDir(scopeDir));
      const remote = await pullAll(target, linked.project);
      assertSameEvents(events, remote, 'the online board');
      settled = remote.length === events.length && readAllEvents(eventsDir(scopeDir)).length === events.length;
    }
    await assertSameBoard(target, linked.project, events);
    writeRemoteConfig(scopeDir, { url, project: linked.project, mode: 'online' });
    return { ...report(), project: linked.project, backup: saved };
  }

  const { storageBytes } = await hub(url, target.token, '/api/imports/limits');
  if (bytesOf(events) > storageBytes) {
    fail(`This board is ${(bytesOf(events) / 1048576).toFixed(1)} MB and the limit is ${(storageBytes / 1048576).toFixed(0)} MB. Nothing was changed.`, 'QUOTA_STORAGE');
  }
  if (dryRun) return { ...report(), dryRun: true };

  const saved = backup(scopeDir, key);
  const { tenantId: project } = await hub(url, target.token, '/api/imports', { method: 'POST', body: { name: name || currentName } });
  try {
    const sent = new Set();
    // Another program may write to the local board during the copy, so go round
    // again until a pass finds nothing new.
    for (;;) {
      events = readAllEvents(eventsDir(scopeDir));
      const waiting = events.filter((event) => !sent.has(event.id));
      if (!waiting.length) break;
      for (const batch of batches(waiting)) {
        await hub(url, target.token, `/api/imports/${project}/events`, { method: 'POST', body: { events: batch } });
        batch.forEach((event) => sent.add(event.id));
      }
    }
    assertSameEvents(events, await pullAll(target, project), 'the online board');
    await hub(url, target.token, `/api/imports/${project}/finish`, { method: 'POST', body: { count: events.length } });
  } catch (error) {
    await hub(url, target.token, `/api/imports/${project}`, { method: 'DELETE' }).catch(() => {});
    error.message = `${error.message}. Your local board is unchanged and still in use.`;
    throw error;
  }
  try {
    await assertSameBoard(target, project, events);
    if (readAllEvents(eventsDir(scopeDir)).length !== events.length) fail('The local board changed during the move. Try again', 'BOARD_CHANGED', { retryable: true });
  } catch (error) {
    await hub(url, target.token, `/api/projects/${project}`, { method: 'DELETE' }).catch(() => {});
    error.message = `${error.message}. Your local board is unchanged and still in use.`;
    throw error;
  }
  writeRemoteConfig(scopeDir, { url, project, mode: 'online' });
  if (token) writeCredential(url, token);
  return { ...report(), project, backup: saved };
}

function* batches(events) {
  let batch = [];
  let size = 0;
  for (const event of events) {
    const bytes = Buffer.byteLength(JSON.stringify(event));
    if (batch.length && (size + bytes > BATCH_BYTES || batch.length === BATCH_EVENTS)) {
      yield batch;
      batch = [];
      size = 0;
    }
    batch.push(event);
    size += bytes;
  }
  if (batch.length) yield batch;
}

export async function moveLocal({ scopeDir, token, dryRun }) {
  const board = onlineBoard(scopeDir) ?? fail('This folder already keeps its board on this computer.', 'INVALID_ARGUMENT');
  const target = { url: board.url, token: credential(board.url, token) };
  const events = await pullAll(target, board.project);
  const { data: shown } = await callHubTool(target, 'scope_workspace_show', { board: board.project });
  const report = { to: 'local', url: board.url, project: board.project, key: shown.key, tickets: shown.tickets.length, events: events.length, bytes: bytesOf(events) };
  if (dryRun) return { ...report, dryRun: true };

  ensureWorkspaceStorageConfig(scopeDir, { mode: 'local' });
  const dir = eventsDir(scopeDir);
  // The local log is from before the board went online, so the hub's copy adds to it.
  const existing = existsSync(dir) ? readAllEvents(dir) : [];
  const known = new Set(events.map((event) => event.id));
  const extra = existing.filter((event) => !known.has(event.id));
  if (extra.length) {
    fail(`This computer has ${extra.length} events for this folder that the online board does not, starting with ${extra[0].id}. Move ${dir} somewhere safe, then try again. Nothing was changed.`, 'LOCAL_BOARD_EXISTS');
  }
  const saved = existing.length ? backup(scopeDir, shown.key) : null;
  for (const event of events) appendEvent(dir, event);
  assertSameEvents(events, readAllEvents(dir), 'the copy on this computer');
  clearRemoteConfig(scopeDir);
  try {
    openWorkspaceDb(scopeDir).db.close();
    await assertSameBoard(target, board.project, readAllEvents(dir));
  } catch (error) {
    writeRemoteConfig(scopeDir, { ...board, mode: 'online' });
    error.message = `${error.message}. This folder still uses the online board.`;
    throw error;
  }
  return { ...report, backup: saved };
}
