import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { once } from 'node:events';
import {
  mkdtempSync, readFileSync, readdirSync, renameSync, rmSync, statSync,
  symlinkSync, writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import { PACK, GUARD } from '../src/event-pack.js';
import { makeEvent, ulid, validateEvent } from '../src/event-schema.js';
import { appendEvent, eventsDir, inspectEventStore, logHasInit, readAllEvents } from '../src/event-store.js';
import { workspaceRevision } from '../src/protocol.js';
import { addComment, applyBatch, createTicket, listComments, listTickets } from '../src/repo.js';
import { syncWithRemote } from '../src/sync-client.js';
import { openWorkspaceDb } from '../src/workspace-open.js';
import {
  ensureWorkspaceStorageConfig, migrateEventsToGit, migrateEventsToLocal,
  packLocalEvents, storageStatus, unpackLocalEvents, workspaceDbPath, writeWorkspaceStorageConfig,
} from '../src/workspace-storage.js';

const apply = { dryRun: false };
const actor = 'packer';
const snapshot = dir => new Map(readdirSync(dir).map(name => [name, readFileSync(join(dir, name))]));
const allocated = dir => readdirSync(dir).reduce((n, name) => n + statSync(join(dir, name)).blocks * 512, 0);

function board(t) {
  const root = mkdtempSync(join(tmpdir(), 'scope-pack-'));
  const env = { HOME: process.env.HOME, USERPROFILE: process.env.USERPROFILE };
  process.env.HOME = process.env.USERPROFILE = root;
  const scope = join(root, '.scope-project');
  ensureWorkspaceStorageConfig(scope);
  const { db } = openWorkspaceDb(scope);
  t.after(() => {
    if (db.open) db.close();
    for (const [key, value] of Object.entries(env)) {
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    }
    rmSync(root, { recursive: true, force: true });
  });
  const { refs } = applyBatch(db, [
    { op: 'create', ref: 'epic', type: 'epic', title: 'Materials' },
    { op: 'create', ref: 'story', type: 'story', parent: '$epic', title: '紙' },
    { op: 'comment', id: '$story', body: 'Keep this\nexactly.' },
  ], { actor });
  return { db, scope, refs, dir: eventsDir(scope) };
}

test('pack, append, rebuild, repack and unpack preserve exact bytes, order, revisions and board operations', t => {
  const { scope, dir, db, refs } = board(t);
  applyBatch(db, Array.from({ length: 80 }, (_, n) =>
    ({ op: 'comment', id: refs.story, body: 'Change ' + n })), { actor });
  // Exercise valid event files with non-default whitespace and Unicode.
  const original = readAllEvents(dir);
  writeFileSync(join(dir, original[0].id + '.json'), JSON.stringify(original[0]) + '\r\n');
  const loose = snapshot(dir);
  const bytes = allocated(dir);
  const revision = workspaceRevision(scope);
  const plan = packLocalEvents(scope);
  assert.equal(plan.dryRun, true);
  assert.equal(plan.eventCount, loose.size);
  assert.deepEqual(snapshot(dir), loose);
  assert.deepEqual(packLocalEvents(scope, apply), { ...plan, dryRun: false });
  const packed = snapshot(dir);
  assert.equal(packed.size, 2);
  assert.equal([...packed.values()].reduce((sum, data) => sum + data.length, 0), plan.afterPayloadBytes);
  t.diagnostic(`event files ${loose.size} -> ${packed.size}, allocated bytes ${bytes} -> ${allocated(dir)}`);
  assert.ok(allocated(dir) < bytes || !bytes);
  assert.deepEqual(readAllEvents(dir), original);
  assert.equal(workspaceRevision(scope), revision);
  assert.equal(storageStatus(scope).eventCount, loose.size);
  assert.equal(storageStatus(scope).packedEvents, loose.size);
  assert.equal(inspectEventStore(dir).committedTransactions, 2);
  assert.equal(inspectEventStore(dir).ok, true);
  assert.equal(logHasInit(dir), true);
  for (const data of packed.values()) {
    const legacy = JSON.parse(data);
    assert.equal(legacy.kind, 'workspace.init', 'legacy backfill must skip this log');
    assert.throws(() => validateEvent(legacy), { code: 'UNSUPPORTED_EVENT_FORMAT' });
  }
  for (const event of original) assert.deepEqual(appendEvent(dir, event), event);
  assert.throws(() => appendEvent(dir, { ...original[0], actor: 'someone' }), /collision/);
  packLocalEvents(scope, apply);
  assert.deepEqual(snapshot(dir), packed);
  applyBatch(db, [{ op: 'comment', id: refs.story, body: 'After packing' }], { actor, ifRevision: revision });
  assert.throws(() => applyBatch(db, [{ op: 'delete', id: refs.story }], { actor, ifRevision: revision }), /stale/);
  const combined = readAllEvents(dir);
  const tail = combined.find(e => e.payload.body === 'After packing');
  assert.equal(tail.baseRevision, revision);
  loose.set(tail.id + '.json', readFileSync(join(dir, tail.id + '.json')));
  db.close();
  rmSync(workspaceDbPath(scope));
  const reopened = openWorkspaceDb(scope);
  try {
    assert.equal(listTickets(reopened.db).length, 2);
    assert.equal(listComments(reopened.db, refs.story).length, 82);
    assert.equal(reopened.db.pragma('integrity_check', { simple: true }), 'ok');
    assert.deepEqual(reopened.db.pragma('foreign_key_check'), []);
  } finally { reopened.db.close(); }
  packLocalEvents(scope, apply);
  assert.deepEqual(readAllEvents(dir), combined);
  assert.equal(unpackLocalEvents(scope).afterFiles, loose.size);
  assert.equal(snapshot(dir).size, 2);
  unpackLocalEvents(scope, apply);
  unpackLocalEvents(scope, apply);
  assert.deepEqual(snapshot(dir), loose);
  assert.deepEqual(readAllEvents(dir), combined);
});

test('incomplete transaction across pack and loose tail stays invisible until committed', t => {
  const { dir, scope } = board(t);
  const first = readAllEvents(dir);
  const transactionId = ulid();
  const members = [0, 1].map(transactionIndex =>
    makeEvent('workspace.set', { name: 'Version ' + transactionIndex }, { actor, transactionId, transactionIndex }));
  appendEvent(dir, members[0]);
  packLocalEvents(scope, apply);
  assert.deepEqual(inspectEventStore(dir).orphanTransactionEvents, [members[0].id]);
  appendEvent(dir, members[1]);
  assert.deepEqual(readAllEvents(dir), first);
  appendEvent(dir, makeEvent('transaction.commit', { transactionId, eventIds: members.map(m => m.id) }, { actor }));
  assert.equal(readAllEvents(dir).length, first.length + 3);
  assert.equal(inspectEventStore(dir).ok, true);
});

test('each interrupted conversion is restartable and preserves a later append', t => {
  const { dir, scope, db, refs } = board(t);
  for (const point of ['pack:published', 'pack:retiring', 'unpack:restoring', 'unpack:verified']) {
    const pack = point.startsWith('pack:');
    (pack ? unpackLocalEvents : packLocalEvents)(scope, apply);
    const operation = pack ? packLocalEvents : unpackLocalEvents;
    const before = readAllEvents(dir);
    process.env.SCOPE_EVENT_FAILPOINT = point;
    try {
      assert.throws(() => operation(scope, apply), /injected event-store failure/);
    } finally { delete process.env.SCOPE_EVENT_FAILPOINT; }
    assert.deepEqual(readAllEvents(dir), before);
    assert.equal(inspectEventStore(dir).ok, true);
    assert.equal(storageStatus(scope).eventCount, before.length);
    addComment(db, refs.story, point, actor);
    const after = readAllEvents(dir);
    assert.equal(after.length, before.length + 1);
    operation(scope, apply);
    assert.deepEqual(readAllEvents(dir), after);
  }
});

test('concurrent cache writers exclude conversion, file-only writers and readers retain every id', async t => {
  const { dir, scope, db } = board(t);
  db.exec('BEGIN IMMEDIATE');
  try { assert.throws(() => packLocalEvents(scope, apply), /locked/); }
  finally { db.exec('ROLLBACK'); }
  const storage = new URL('../src/workspace-storage.js', import.meta.url).href;
  const worker = spawn(process.execPath, ['--input-type=module', '-e', `
    import { packLocalEvents, unpackLocalEvents } from '${storage}';
    console.log('ready');
    for (let i = 0; i < 6; i++) {
      packLocalEvents(process.argv[1], { dryRun: false });
      unpackLocalEvents(process.argv[1], { dryRun: false });
    }
  `, scope]);
  const finished = once(worker, 'close');
  let stderr = '';
  worker.stderr.on('data', data => { stderr += data; });
  await once(worker.stdout, 'data');
  const ids = new Set(readAllEvents(dir).map(e => e.id));
  for (let i = 0; i < 60; i++) {
    const event = makeEvent('workspace.set', { name: 'Concurrent ' + i }, { actor });
    appendEvent(dir, event);
    ids.add(event.id);
    assert.deepEqual(new Set(readAllEvents(dir).map(e => e.id)), ids);
  }
  assert.equal((await finished)[0], 0, stderr);
  assert.deepEqual(new Set(readAllEvents(dir).map(e => e.id)), ids);
});

test('sync pushes the committed union and recognizes echoes without rematerializing packed ids', async t => {
  const { dir, scope, db } = board(t);
  packLocalEvents(scope, apply);
  createTicket(db, { title: 'New on this computer', type: 'story', actor });
  const remoteEvent = makeEvent('workspace.set', { description: 'From peer' }, { actor });
  const sync = () => syncWithRemote(db, scope, {
    remote: 'https://test.invalid', remoteWorkspace: 'test',
    fetchImpl: async (url, options) => {
      if (url.includes('/push')) {
        assert.deepEqual(JSON.parse(options.body).events, readAllEvents(dir));
        return Response.json({ accepted: [] });
      }
      const events = readAllEvents(dir);
      if (!events.some(e => e.id === remoteEvent.id)) events.push(remoteEvent);
      return Response.json({ events, cursor: remoteEvent.id });
    },
  });
  assert.equal((await sync()).applied, 1);
  assert.equal((await sync()).applied, 0);
  assert.equal(readdirSync(dir).length, 4);
  assert.equal(db.prepare('SELECT description FROM workspace').get().description, 'From peer');
});

test('a missing or damaged pack fails closed even for backfill, tolerant read and doctor', t => {
  const { dir, scope } = board(t);
  packLocalEvents(scope, apply);
  const path = join(dir, PACK);
  const original = readFileSync(path);
  rmSync(path);
  assert.throws(() => logHasInit(dir), /missing/);
  assert.throws(() => readAllEvents(dir, { tolerant: true }), /missing/);
  assert.throws(() => appendEvent(dir, makeEvent('workspace.set', { name: 'Bad' }, { actor })), /missing/);
  assert.equal(inspectEventStore(dir).ok, false);
  writeFileSync(path, JSON.stringify({ ...JSON.parse(original), data: 'damaged' }));
  assert.throws(() => packLocalEvents(scope, apply), /checksum/);
  assert.throws(() => unpackLocalEvents(scope, apply), /checksum/);
  assert.equal(inspectEventStore(dir).ok, false);
  writeFileSync(path, original);
  writeFileSync(join(dir, GUARD), '{}');
  assert.throws(() => readAllEvents(dir), /guard/);
});

test('a conflicting loose copy cannot overwrite a packed id or be retired', t => {
  const { dir, scope } = board(t);
  packLocalEvents(scope, apply);
  const event = readAllEvents(dir)[0];
  writeFileSync(join(dir, event.id + '.json'), JSON.stringify({ ...event, actor: 'other' }));
  const conflict = snapshot(dir);
  assert.throws(() => appendEvent(dir, event), /differs/);
  assert.throws(() => readAllEvents(dir, { tolerant: true }), /differs/);
  assert.throws(() => packLocalEvents(scope, apply), /differs/);
  assert.throws(() => unpackLocalEvents(scope, apply), /differs/);
  assert.equal(inspectEventStore(dir).ok, false);
  assert.deepEqual(snapshot(dir), conflict);
});

test('CLI defaults to preview, retains request identity and restores the original revision', t => {
  const { scope, dir } = board(t);
  const cli = fileURLToPath(new URL('../bin/scope.js', import.meta.url));
  const run = (...args) => {
    const result = spawnSync(process.execPath, [cli, '--json', ...args], {
      cwd: scope, env: { ...process.env, SCOPE_DIR: scope }, encoding: 'utf8',
    });
    assert.equal(result.status, 0, result.stderr || result.stdout);
    return JSON.parse(result.stdout);
  };
  const create = () => run('--request-id', 'once', 'ticket', 'create', 'Exactly once');
  const { meta: { revision } } = create();
  const before = snapshot(dir);
  assert.equal(run('events', 'pack').data.dryRun, true);
  assert.deepEqual(snapshot(dir), before);
  assert.equal(run('events', 'pack', '--apply').meta.revision, revision);
  assert.equal(run('doctor').data.ok, true);
  assert.equal(create().meta.replayed, true);
  assert.equal(run('events', 'unpack', '--apply').meta.revision, revision);
  assert.deepEqual(snapshot(dir), before);
});

test('conversion refuses unsafe paths, aliases, git and online boards and prevents migration of packs', t => {
  const { dir, scope } = board(t);
  const name = readdirSync(dir)[0];
  const alias = join(dir, 'alias.json');
  symlinkSync(join(dir, name), alias);
  assert.throws(() => packLocalEvents(scope, apply), /regular file/);
  rmSync(alias);
  renameSync(join(dir, name), alias);
  assert.throws(() => packLocalEvents(scope, apply), /losslessly/);
  renameSync(alias, join(dir, name));
  writeFileSync(join(scope, 'remote.json'), JSON.stringify({ mode: 'online', project: 'example', url: 'https://test.invalid' }));
  assert.throws(() => packLocalEvents(scope, apply), /machine-local/);
  rmSync(join(scope, 'remote.json'));
  packLocalEvents(scope, apply);
  assert.throws(() => migrateEventsToGit(scope), /unpack/);
  assert.throws(() => migrateEventsToLocal(scope), /unpack/);
  unpackLocalEvents(scope, apply);
  migrateEventsToGit(scope);
  assert.throws(() => packLocalEvents(scope, apply), /machine-local/);
  const original = readFileSync(join(dir, name));
  writeFileSync(join(dir, name), 'different bytes');
  assert.throws(() => migrateEventsToLocal(scope), /different events/);
  assert.deepEqual(readFileSync(join(scope, 'events', name)), original);
  writeWorkspaceStorageConfig(scope, { id: '../unsafe', mode: 'local' });
  assert.throws(() => packLocalEvents(scope, apply), /machine-local/);
});
