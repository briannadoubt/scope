import test from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import pg from 'pg';

import { createTempScope } from './helpers.js';
import { EVENT_FORMAT_VERSION, EVENT_KINDS, makeEvent, nextStamp, validateEvent } from '../src/event-schema.js';
import { appendEvent, eventsDir, readAllEvents } from '../src/event-store.js';
import { applyEvents, replayInto } from '../src/replay.js';
import { canonicalMax, isTailAppend } from '../src/pg/incremental.js';
import { createTicket, getTicket, listRelations, listComments, listTickets, searchTickets, updateTicket } from '../src/repo.js';
import { activeLease, claimTicket, completeWork, createHandoff, executionState, finishAttempt, readiness, releaseLease, renewLease } from '../src/agent-runtime.js';
import { syncWithRemote } from '../src/sync-client.js';
import { getMeta, setMeta } from '../src/db.js';
import { ensureSchema } from '../src/pg/schema.js';
import { snapshotState, uploadEvents } from '../src/pg/store.js';
import { closePool, getPool, pgUrl } from '../src/pg/pool.js';
import { ulid } from '../src/ulid.js';

process.env.SCOPE_PG_URL ||= 'postgres://scope:scope@localhost:5433/scope_test';
let available = false;
try {
  const client = new pg.Client({ connectionString: pgUrl(), connectionTimeoutMillis: 1500 });
  await client.connect(); await client.end(); available = true;
} catch { /* skip */ }
const skip = available ? false : 'no Postgres reachable (run: docker compose up -d)';

const folder = new URL('./convergence/', import.meta.url);
const fixtures = readdirSync(folder).filter((name) => name.endsWith('.json'))
  .map((name) => ({ name: name.slice(0, -5), ...JSON.parse(readFileSync(new URL(name, folder), 'utf8')) }));

/** Repeatable randomness, so a failing order can be run again. */
function random(seed) {
  let state = seed;
  return () => { state = (Math.imul(state, 1664525) + 1013904223) >>> 0; return state / 2 ** 32; };
}

function shuffled(items, next) {
  const out = [...items];
  for (let i = out.length - 1; i > 0; i -= 1) {
    const j = Math.floor(next() * (i + 1));
    [out[i], out[j]] = [out[j], out[i]];
  }
  return out;
}

/** Split into deliveries of 1 to 3 events. */
function deliveries(items, next) {
  const out = [];
  for (let i = 0; i < items.length;) { const n = 1 + Math.floor(next() * 3); out.push(items.slice(i, i + n)); i += n; }
  return out;
}

const byText = (a, b) => (String(a) < String(b) ? -1 : 1);

function boardOf(db, now) {
  const tickets = listTickets(db).sort((a, b) => a.number - b.number);
  return {
    tickets: tickets.map((t) => ({
      id: t.id, former_id: t.former_id ?? null, title: t.title, status: t.status, priority: t.priority, labels: t.labels,
      parent: t.parent_id ?? null, comments: listComments(db, t.id).map((c) => c.body), held_by: activeLease(db, t.id, new Date(now))?.agent ?? null,
    })),
    relations: db.prepare('SELECT from_ticket_id AS a, type, to_ticket_id AS b FROM ticket_relations').all()
      .map((r) => [r.a, r.type, r.b]).sort(byText),
  };
}

for (const fixture of fixtures) {
  test(`same board in any order: ${fixture.name}`, () => {
    const { db, cleanup } = createTempScope();
    try {
      fixture.events.forEach(validateEvent);
      for (let seed = 1; seed <= 40; seed += 1) {
        const next = random(seed);
        const events = shuffled(fixture.events, next);
        replayInto(db, events);
        assert.deepEqual(boardOf(db, fixture.now), fixture.board, `all at once, order ${seed}`);

        replayInto(db, []);
        const seen = [];
        for (const delivery of deliveries(events, next)) {
          seen.push(...delivery);
          applyEvents(db, seen, delivery);
        }
        assert.deepEqual(boardOf(db, fixture.now), fixture.board, `a few at a time, order ${seed}`);
      }
    } finally { cleanup(); }
  });
}

test('the hosted database builds the same boards in any order', { skip }, async () => {
  const pool = getPool();
  await ensureSchema(pool);
  try {
    await Promise.all(fixtures.flatMap((fixture) => [1, 2, 3, 4].map(async (seed) => {
      const tenant = `conv-${ulid()}`;
      const next = random(seed);
      for (const delivery of deliveries(shuffled(fixture.events, next), next)) await uploadEvents(pool, tenant, delivery);
      const { state } = await snapshotState(pool, tenant);
      const board = {
        tickets: state.tickets.sort((a, b) => a.number - b.number).map((t) => ({
          id: t.id, title: t.title, status: t.status, priority: t.priority, labels: t.labels,
          parent: t.parent_id ?? null, comments: state.comments.filter((c) => c.ticket_id === t.id).map((c) => c.body),
        })),
        relations: state.relations.map((r) => [r.from_ticket_id, r.type, r.to_ticket_id]).sort(byText),
      };
      const expected = {
        // The hub's database keeps the claims but does not decide who holds a ticket or show old numbers.
        tickets: fixture.board.tickets.map(({ former_id, held_by, ...ticket }) => ticket),
        relations: fixture.board.relations,
      };
      assert.deepEqual(board, expected, `${fixture.name}, order ${seed}`);
    })));
  } finally { await closePool(); }
});

/** Two devices with the same board, which have not talked since. */
function twoDevices(title = 'Shared') {
  const a = createTempScope();
  const b = createTempScope();
  const ticket = createTicket(a.db, { type: 'story', title });
  const copy = (from, to) => {
    const known = new Set(readAllEvents(eventsDir(to.scopeDir)).map((e) => e.id));
    const fresh = readAllEvents(eventsDir(from.scopeDir)).filter((e) => !known.has(e.id));
    for (const event of fresh) appendEvent(eventsDir(to.scopeDir), event);
    replayInto(to.db, readAllEvents(eventsDir(to.scopeDir)));
    setMeta(to.db, 'applied_event_count', readAllEvents(eventsDir(to.scopeDir)).length);
  };
  copy(a, b);
  return { a, b, ticket, sync() { copy(a, b); copy(b, a); }, cleanup() { a.cleanup(); b.cleanup(); } };
}

test('an edit beats everything its author could see, even from a fast clock', () => {
  const { a, b, ticket, sync, cleanup } = twoDevices();
  try {
    const tomorrow = Date.now() + 86_400_000;
    const uid = getTicket(a.db, ticket.id).uid;
    appendEvent(eventsDir(a.scopeDir), makeEvent('ticket.set_field', { ticketId: uid, field: 'title', value: 'From a fast clock' },
      { actor: 'ana', ts: new Date(tomorrow).toISOString(), hlc: nextStamp(null, tomorrow) }));
    sync();
    assert.equal(getTicket(b.db, ticket.id).title, 'From a fast clock');
    updateTicket(b.db, ticket.id, { title: 'Edited after seeing it' }, 'ben');
    sync();
    for (const device of [a, b]) assert.equal(getTicket(device.db, ticket.id).title, 'Edited after seeing it');
    // A cache made before Scope kept the latest stamp has to look in the log.
    b.db.prepare("DELETE FROM meta WHERE key='last_stamp'").run();
    updateTicket(b.db, ticket.id, { title: 'And again' }, 'ben');
    sync();
    assert.equal(getTicket(a.db, ticket.id).title, 'And again');
  } finally { cleanup(); }
});

test('a stamp is always later than the one before it', () => {
  assert.equal(nextStamp(null, 1_787_443_200_000), '1787443200000-000000');
  assert.equal(nextStamp('1787443200000-000004', 1_787_443_200_000), '1787443200000-000005');
  assert.equal(nextStamp('1787443200009-000004', 1_787_443_200_000), '1787443200009-000005');
  assert.equal(nextStamp('1787443200000-999999', 1_787_443_200_000), '1787443200001-000000');
  assert.equal(nextStamp('1787443200000-000004', 1_787_443_200_001), '1787443200001-000000');
});

test('the newest applied change keeps its stamp, so a change that belongs earlier is not treated as new', () => {
  const event = (id, ts, hlc) => ({ id, ts, hlc });
  const newest = canonicalMax([event('B', '2026-12-01T10:00:00.000Z', '1796119300000-000000')]);
  assert.equal(isTailAppend(newest, [event('C', '2026-12-01T10:00:01.000Z', '1796119200000-000000')]), false);
});

test('the earlier of two claims made apart wins, and the other agent is told to stop', () => {
  const { a, b, ticket, sync, cleanup } = twoDevices();
  try {
    const at = (seconds) => new Date(Date.parse('2026-12-01T10:00:00Z') + seconds * 1000);
    const late = claimTicket(b.db, ticket.id, { agent: 'ben-agent', now: at(5) });
    const early = claimTicket(a.db, ticket.id, { agent: 'ana-agent', now: at(0) });
    sync();
    const stop = (error) => error.code === 'LEASE_SUPERSEDED' && /ana-agent claimed .* first/.test(error.message);
    for (const { db } of [a, b]) {
      assert.equal(activeLease(db, ticket.id, at(10)).agent, 'ana-agent');
      assert.equal(readiness(db, ticket.id, { now: at(10) }).lease.agent, 'ana-agent');
      assert.equal(executionState(db, ticket.id, { now: at(10) }).agent, 'ana-agent');
    }
    const lateAttempt = late.attempt.attemptId;
    assert.throws(() => renewLease(b.db, late.lease.leaseId, { agent: 'ben-agent', now: at(10) }), stop);
    assert.throws(() => completeWork(b.db, ticket.id, { agent: 'ben-agent', attemptId: lateAttempt, now: at(10) }), stop);
    assert.throws(() => createHandoff(b.db, ticket.id, { agent: 'ben-agent', attemptId: lateAttempt, summary: 'x', now: at(10) }), stop);
    releaseLease(b.db, late.lease.leaseId, { agent: 'ben-agent', now: at(11) });
    sync();
    renewLease(a.db, early.lease.leaseId, { agent: 'ana-agent', now: at(12) });
    completeWork(a.db, ticket.id, { agent: 'ana-agent', attemptId: early.attempt.attemptId, now: at(13) });
    sync();
    assert.equal(getTicket(b.db, ticket.id).status, 'done');
  } finally { cleanup(); }
});

test('work finished on a superseded claim still counts once nobody holds the ticket', () => {
  const { a, b, ticket, sync, cleanup } = twoDevices();
  try {
    const at = (seconds) => new Date(Date.parse('2026-12-01T10:00:00Z') + seconds * 1000);
    const early = claimTicket(a.db, ticket.id, { agent: 'ana-agent', now: at(0) });
    const late = claimTicket(b.db, ticket.id, { agent: 'ben-agent', now: at(5) });
    completeWork(b.db, ticket.id, { agent: 'ben-agent', attemptId: late.attempt.attemptId, now: at(8) });
    sync();
    for (const { db } of [a, b]) assert.equal(executionState(db, ticket.id, { now: at(10) }).agent, 'ana-agent');
    finishAttempt(a.db, early.attempt.attemptId, { agent: 'ana-agent', outcome: 'cancelled', now: at(11) });
    sync();
    for (const { db } of [a, b]) {
      const state = executionState(db, ticket.id, { now: at(12) });
      assert.deepEqual([state.phase, state.agent, state.lease.leaseId], ['succeeded', 'ben-agent', late.lease.leaseId]);
      assert.equal(getTicket(db, ticket.id).status, 'done');
    }
  } finally { cleanup(); }
});

test('a ticket can be claimed again after a release stamped by a faster clock', () => {
  const { a, b, ticket, sync, cleanup } = twoDevices();
  try {
    const at = (seconds) => new Date(Date.parse('2026-12-01T10:00:00Z') + seconds * 1000);
    const first = claimTicket(a.db, ticket.id, { agent: 'ana-agent', now: at(60) });
    releaseLease(a.db, first.lease.leaseId, { agent: 'ana-agent', now: at(90) });
    sync();
    const second = claimTicket(b.db, ticket.id, { agent: 'ben-agent', now: at(30) });
    sync();
    for (const { db } of [a, b]) assert.equal(activeLease(db, ticket.id, at(100)).leaseId, second.lease.leaseId);
  } finally { cleanup(); }
});

test('a renumbered ticket shows its old number, and searching for that number finds it', () => {
  const { a, b, sync, cleanup } = twoDevices();
  try {
    const first = createTicket(a.db, { type: 'story', title: 'Apple' });
    const second = createTicket(b.db, { type: 'story', title: 'Banana' });
    assert.equal(first.id, second.id);
    sync();
    for (const { db } of [a, b]) {
      const moved = listTickets(db).find((t) => t.former_id);
      assert.equal(moved.former_id, first.id);
      assert.notEqual(moved.id, first.id);
      assert.equal(getTicket(db, moved.id).former_id, first.id);
      assert.equal(getTicket(db, first.id).former_id, undefined);
      for (const query of [first.id, first.id.toLowerCase(), String(first.number)])
        assert.deepEqual(searchTickets(db, query).slice(0, 2).map((t) => t.id), [first.id, moved.id], query);
      assert.equal(listRelations(db, moved.id).length, 0);
    }
  } finally { cleanup(); }
});

test('a change from a newer Scope is kept for after an upgrade, and nothing on its page is lost', async () => {
  const { a, ticket, cleanup } = twoDevices();
  try {
    const uid = getTicket(a.db, ticket.id).uid;
    const known = makeEvent('ticket.set_field', { ticketId: uid, field: 'title', value: 'Changed' }, { actor: 'ben' });
    const unknown = { ...known, id: ulid(), kind: 'ticket.teleport', payload: { ticketId: uid } };
    const json = (body) => ({ ok: true, status: 200, json: async () => body, clone() { return this; } });
    const fetchImpl = async (url) => json(String(url).includes('/push')
      ? { accepted: [], duplicates: [], renumbered: [] } : { events: [known, unknown], cursor: unknown.id });
    const remote = { remote: 'https://hub.test', remoteWorkspace: 'w', fetchImpl };
    const upgrade = (error) => error.code === 'UNSUPPORTED_EVENT_FORMAT' && /ticket\.teleport.*Upgrade Scope/s.test(error.message);
    const before = readAllEvents(eventsDir(a.scopeDir)).length;
    await assert.rejects(syncWithRemote(a.db, a.scopeDir, remote), upgrade);
    assert.equal(readAllEvents(eventsDir(a.scopeDir)).length, before);
    assert.equal(getMeta(a.db, 'sync_cursor:https://hub.test:w'), null, 'the page is fetched again next time');
  } finally { cleanup(); }
});

for (const [app, file, start, end, version] of [
  ['iOS', '../App/Sources/Local/BoardEvent.swift', 'static let kinds', 'var isFromNewerVersion', 'formatVersion'],
  ['Android', '../Android/app/src/main/java/com/briannadoubt/scope/local/BoardEvent.kt', 'val kinds', 'private val optionalTexts', 'FORMAT_VERSION'],
]) test(`the ${app} app knows every kind of change`, () => {
  const source = readFileSync(new URL(file, import.meta.url), 'utf8');
  const listed = source.slice(source.indexOf(start), source.indexOf(end)).match(/"[a-z_.]+"/g);
  assert.deepEqual(listed.map((kind) => kind.slice(1, -1)).sort(), [...EVENT_KINDS].sort());
  assert.match(source, new RegExp(`${version} = ${EVENT_FORMAT_VERSION}\\b`));
});
