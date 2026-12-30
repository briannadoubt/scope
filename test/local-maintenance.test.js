import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import test from 'node:test';
import { gunzipSync } from 'node:zlib';

import { claimTicket } from '../src/agent-runtime.js';
import { getMeta } from '../src/db.js';
import { makeEvent } from '../src/event-schema.js';
import { appendEvent, eventsDir, readAllEvents } from '../src/event-store.js';
import { extractLocalHistory, pruneLocal, supersededRenewals } from '../src/local-maintenance.js';
import { readReceipt, workspaceRevision, writeReceipt } from '../src/protocol.js';
import { syncFromLog } from '../src/replay.js';
import { addComment, applyBatch, getWorkspace, listComments } from '../src/repo.js';
import { openWorkspaceDb } from '../src/workspace-open.js';
import { ensureWorkspaceStorageConfig, migrateEventsToGit, migrateEventsToLocal } from '../src/workspace-storage.js';

const actor = 'codex:session:1234567890abcdef12345678';
const snapshot = dir => new Map(readdirSync(dir).map(name => [name, readFileSync(join(dir, name))]));
function beat(offset, patch = {}, envelope = {}) {
  const time = Date.parse('2026-10-01T12:00:00Z') + offset;
  const seenAt = new Date(time).toISOString();
  return makeEvent('agent.heartbeat', {
    agentId: actor, status: 'online', capabilities: [], metadata: {},
    seenAt, expiresAt: new Date(time + 120_000).toISOString(), ...patch,
  }, { actor, ts: seenAt, ...envelope });
}

function fixture(t, count = 6) {
  const home = mkdtempSync(join(tmpdir(), 'scope-clean-'));
  const original = process.env.HOME;
  process.env.HOME = home;
  const scope = join(home, 'project', '.scope');
  const { id } = ensureWorkspaceStorageConfig(scope);
  const { db } = openWorkspaceDb(scope);
  t.after(() => {
    if (db.open) db.close();
    process.env.HOME = original;
    rmSync(home, { recursive: true, force: true });
    delete process.env.SCOPE_EVENT_FAILPOINT;
  });
  const key = getWorkspace(db).key;
  const dir = eventsDir(scope);
  const { refs } = applyBatch(db, [
    { op: 'create', type: 'story', title: 'Preserve', status: 'todo', ref: 's' },
    { op: 'comment', id: '$s', body: 'First' },
  ], { actor });
  const start = beat(-60_000);
  appendEvent(dir, makeEvent('agent.register', {
    ...start.payload, registeredAt: start.ts, provider: 'openai', displayName: actor,
  }, { actor, ts: start.ts }));
  for (let i = 0; i < count; i++) appendEvent(dir, beat(i * 60_000), { durable: false });
  syncFromLog(db, scope);
  const prune = options => pruneLocal(id, { renewals: true, key, ...options });
  return { scope, home, db, dir, key, id, prune, ticket: refs.s };
}

test('only superseded identical automatic renewals inside a continuous run qualify', () => {
  const a = beat(0), b = beat(60_000), c = beat(120_000);
  const registration = { kind: 'agent.register', actor, payload: { agentId: actor, provider: 'openai' } };
  const drops = (...list) => [...supersededRenewals([registration, ...list])];
  assert.equal(supersededRenewals([a,b,c]).size, 0, 'unknown registration');
  assert.deepEqual(drops(a,b,c), [b.id]);
  assert.deepEqual(drops(a,b,beat(180_000)), [], 'expiry boundary');
  assert.deepEqual(drops(a,b,beat(59_950)), [], 'later write has shorter remaining expiry');
  const late = beat(59_950);
  assert.deepEqual(drops(a, b, late, c).sort(), [b.id, late.id].sort());
  for (const patch of [
    { metadata: { location: 'new' } }, { capabilities: ['review'] },
    { status: 'busy' }, { status: 'away' }, { status: 'offline' },
    { expiresAt: '2026-10-01T12:09:00.000Z' }, { additionalData: true },
  ]) assert.deepEqual(drops(a, beat(60_000, patch), c), []);
  for (const envelope of [
    { actor: 'someone' }, { model: 'agent' }, { requestId: 'req', requestCommand: 'agent heartbeat' },
    { transactionId: b.id, transactionIndex: 0 }, { kind: 'agent.register' },
  ]) assert.deepEqual(drops(a, { ...b, ...envelope }, c), []);
});

test('dry run, exact bytes, named duplicates, recovery, ordinary writes and idempotent rerun', t => {
  const { home, scope, dir, db, ticket, prune, key, id } = fixture(t);
  const before = snapshot(dir);
  const [name, bytes] = before.entries().next().value;
  const backups = join(dirname(dir), 'backups', 'repo-events-123');
  const legacy = join(dirname(dir), 'events.backup-old');
  const duplicates = 'test-duplicate-events-files';
  for (const path of [backups, legacy, join(home, '.scope', duplicates)]) {
    mkdirSync(path, { recursive: true });
    writeFileSync(join(path, name.replace('.json', ' 2.json')), bytes);
  }
  writeFileSync(join(backups, name), Buffer.concat([bytes, Buffer.from('\n')]));
  writeFileSync(join(backups, 'note.txt'), 'keep');
  writeReceipt(scope, 'req', 'create', { ok: true });
  const receipt = readReceipt(scope, 'req');
  const plan = prune({ duplicates });
  assert.equal(plan.duplicates, 3);
  assert.equal(plan.renewals, 4);
  assert.equal(plan.kept.length, 2);
  assert.deepEqual(snapshot(dir), before);
  assert.equal(readdirSync(backups).length, 3);
  const result = prune({ duplicates, apply: plan.plan });
  assert.equal(result.after, workspaceRevision(scope));
  assert.equal(result.afterEvents, Number(getMeta(db, 'applied_event_count')));
  assert.deepEqual(readReceipt(scope, 'req'), receipt);
  assert.equal(readFileSync(join(backups, 'note.txt'), 'utf8'), 'keep');
  assert.equal(readdirSync(backups).length, 2);
  const archive = JSON.parse(gunzipSync(readFileSync(result.recovery)));
  assert.equal(archive.copies.length, 3);
  assert.equal(archive.removed.length, 4);
  const restored = extractLocalHistory(result.recovery, join(home, 'restore'));
  assert.deepEqual(snapshot(restored.directory), before);
  assert.equal(restored.state, result.state);
  assert.throws(() => extractLocalHistory(result.recovery, dirname(dir)), /EEXIST/);
  assert.equal(prune({ duplicates }).renewals, 0);
  assert.equal(prune({ duplicates }).duplicates, 0);
  addComment(db, ticket, 'Later', actor);
  assert.equal(listComments(db, ticket).length, 2);
  assert.throws(() => prune({ duplicates, apply: plan.plan }), /plan changed/);
  const cli = spawnSync(process.execPath, [resolve('bin/scope.js'), '--json', 'events', 'prune-local', id,
    '--key', key, '--dry-run'], { cwd: home, encoding: 'utf8' });
  assert.equal(cli.status, 0, cli.stderr);
  assert.equal(JSON.parse(cli.stdout).data.revision, workspaceRevision(scope));
});

test('refuses stale dry runs, active leases, a competing writer and unsafe paths', t => {
  const { dir, prune, home, ticket, db, id, key } = fixture(t);
  const { plan } = prune();
  const before = snapshot(dir);
  assert.throws(() => prune({ key: 'NOPE' }), /key mismatch/);
  assert.throws(() => pruneLocal('../' + id, { key }), /workspace ID/);
  assert.throws(() => prune({ duplicates: '../copies' }), /duplicates folder/);
  db.transaction(() => {
    assert.throws(() => prune({ apply: plan }), /locked/);
  }).immediate();
  assert.deepEqual(snapshot(dir), before);
  const legacy = join(dirname(dir), 'events.backup-old');
  symlinkSync(home, legacy);
  assert.throws(() => prune({ apply: plan }), /unsafe directory/);
  rmSync(legacy);
  addComment(db, ticket, 'Arrived during review', actor);
  assert.throws(() => prune({ apply: plan }), /plan changed/);
  claimTicket(db, ticket, { agent: 'other' });
  assert.throws(() => prune(), /active lease/);
  assert.equal(listComments(db, ticket).length, 2);
  for (const [name, bytes] of before) assert.deepEqual(readFileSync(join(dir, name)), bytes);
});

test('failed retirement rolls back, interrupted batches resume with later writes intact', t => {
  const { dir, prune, scope, ticket, db } = fixture(t, 270);
  const before = snapshot(dir);
  const { plan, state } = prune();
  process.env.SCOPE_EVENT_FAILPOINT = 'prune:retiring';
  assert.throws(() => prune({ apply: plan }), /interrupted/);
  assert.deepEqual(snapshot(dir), before);
  process.env.SCOPE_EVENT_FAILPOINT = 'prune:batch';
  assert.throws(() => prune({ apply: plan }), /after batch/);
  delete process.env.SCOPE_EVENT_FAILPOINT;
  assert.equal(syncFromLog(db, scope).rebuilt, false);
  assert.equal(prune().state, state);
  addComment(db, ticket, 'Later', actor);
  const again = prune();
  assert.ok(again.renewals > 0);
  prune({ apply: again.plan });
  assert.equal(listComments(db, ticket).length, 2);
  assert.equal(readAllEvents(dir).filter(e => e.kind === 'agent.heartbeat').length, 3);
  assert.equal(prune().renewals, 0);
});

test('moving to local keeps the live board loose and verifies a compact, recoverable backup', t => {
  const { home, scope, db, dir } = fixture(t);
  const original = snapshot(dir);
  db.close();
  migrateEventsToGit(scope);
  const repoDir = join(scope, 'events');
  assert.deepEqual(snapshot(repoDir), original);
  const staged = migrateEventsToLocal(scope, { dryRun: true });
  assert.ok(staged.backup.endsWith('.pack'));
  assert.deepEqual(snapshot(repoDir), original);
  const result = migrateEventsToLocal(scope);
  assert.deepEqual(snapshot(dir), original);
  assert.equal(readdirSync(result.backup).length, 2);
  assert.deepEqual(readAllEvents(result.backup), readAllEvents(dir));
  const restored = extractLocalHistory(result.backup, join(home, 'recovered'));
  assert.deepEqual(snapshot(restored.directory), original);
  assert.equal(restored.revision, workspaceRevision(scope));
});
