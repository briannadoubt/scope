import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdtempSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import pg from 'pg';

import { closePool, getPool, pgUrl } from '../src/pg/pool.js';
import { pullEvents } from '../src/pg/store.js';
import { ensureHostedAuthReady } from '../src/auth_hosted/cloud-auth.js';
import { createProjectBoard } from '../src/auth_hosted/tenant-board.js';
import { setMembership, upsertAccount } from '../src/auth_hosted/membership.js';
import { mintAccessToken } from '../src/auth_hosted/sessions.js';
import { closeAllReplicas, ensureReplica, evictReplica, mutateReplica, refreshReplica } from '../src/auth_hosted/tenant-replica.js';
import { createTicket, listTickets } from '../src/repo.js';

/** SCP-355: an online board only says yes once the change is saved. */
process.env.SCOPE_PG_URL ||= 'postgres://scope:scope@localhost:5433/scope_test';
process.env.SCOPE_JWT_SECRET ||= 'scope-test-jwt-secret-9f3a7c1e2b8d4506';
const tenantDir = mkdtempSync(join(tmpdir(), 'scope-online-'));
process.env.SCOPE_TENANT_DIR = tenantDir;

let available = false;
try {
  const c = new pg.Client({ connectionString: pgUrl(), connectionTimeoutMillis: 1500 });
  await c.connect(); await c.end(); available = true;
} catch { /* skip */ }
const skip = available ? false : 'no Postgres reachable (run: docker compose up -d)';
const uniq = (p) => `${p}_${process.pid}_${Math.floor(performance.now() * 1000)}`;

let pool;
if (!skip) {
  pool = await ensureHostedAuthReady();
  test.after(async () => { closeAllReplicas(); await closePool(); rmSync(tenantDir, { recursive: true, force: true }); });
}

async function board() {
  const accountId = await upsertAccount(pool, { email: `${uniq('o')}@t.test`, provider: 'github', providerSub: uniq('o') });
  const { tenantId } = await createProjectBoard(pool, { accountId, name: 'Online' });
  return { accountId, tenantId };
}

async function startHub() {
  const child = spawn(process.execPath, [fileURLToPath(new URL('./fixtures-hosted-hub.mjs', import.meta.url))], {
    env: { ...process.env, SCOPE_CLOUD: '1' }, stdio: ['pipe', 'pipe', 'inherit'],
  });
  const [base] = await new Promise((done, fail) => {
    createInterface({ input: child.stdout }).once('line', (line) => done([line]));
    child.once('exit', (code) => fail(new Error(`hub exited ${code}`)));
  });
  return { base, stop: () => new Promise((done) => { child.once('exit', done); child.stdin.end(); }) };
}

const call = (base, token, tenantId, method, path, body) => fetch(`${base}${path}`, {
  method,
  headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}`, 'X-Scope-Project': tenantId },
  ...(body ? { body: JSON.stringify(body) } : {}),
});

test('two hub processes: one winner per claim, and no write is lost', { skip }, async () => {
  const { accountId, tenantId } = await board();
  const token = mintAccessToken({ sub: accountId });
  const hubs = await Promise.all([startHub(), startHub()]);
  try {
    // Concurrent creates across processes must get distinct ids.
    const made = await Promise.all(Array.from({ length: 10 }, async (_, i) => {
      const res = await call(hubs[i % 2].base, token, tenantId, 'POST', '/api/tickets', { type: 'story', title: `T${i}`, status: 'todo' });
      assert.equal(res.status, 201);
      return (await res.json()).id;
    }));
    assert.equal(new Set(made).size, 10, 'every ticket got its own id');

    for (const id of made.slice(0, 3)) {
      const results = await Promise.all(Array.from({ length: 6 }, (_, i) =>
        call(hubs[i % 2].base, token, tenantId, 'POST', '/api/agent/claim', { ticketId: id, agent: `agent-${i}` })));
      assert.equal(results.filter((r) => r.status === 201).length, 1, `exactly one claim on ${id} wins`);
      assert.ok(results.filter((r) => r.status !== 201).every((r) => r.status === 400));
    }

    // Both processes read the same board straight after the writes.
    const views = await Promise.all(hubs.map(async (h) =>
      (await (await call(h.base, token, tenantId, 'GET', '/api/tickets')).json()).map((t) => [t.id, t.status])));
    assert.equal(views[0].length, 10);
    assert.deepEqual(views[0], views[1]);
  } finally { await Promise.all(hubs.map((h) => h.stop())); }
});

test('rejected requests save nothing, unknown routes are 404, viewers cannot write', { skip }, async () => {
  const { accountId, tenantId } = await board();
  const token = mintAccessToken({ sub: accountId });
  const viewer = await upsertAccount(pool, { email: `${uniq('v')}@t.test`, provider: 'github', providerSub: uniq('v') });
  await setMembership(pool, { tenantId, accountId: viewer, role: 'viewer' });
  const hub = await startHub();
  try {
    const before = (await pullEvents(pool, tenantId)).count;
    assert.equal((await call(hub.base, token, tenantId, 'POST', '/api/tickets', { type: 'nope', title: 'x' })).status, 400);
    assert.equal((await call(hub.base, token, tenantId, 'POST', '/api/no-such-route', {})).status, 404);
    assert.equal((await call(hub.base, mintAccessToken({ sub: viewer }), tenantId, 'POST', '/api/tickets', { type: 'story', title: 'x' })).status, 403);
    assert.equal((await pullEvents(pool, tenantId)).count, before);
  } finally { await hub.stop(); }
});

test('a save that fails is reported and leaves no trace', { skip }, async () => {
  const { accountId, tenantId } = await board();
  const rep = await ensureReplica(pool, tenantId);
  await mutateReplica(pool, rep, ({ db }) => createTicket(db, { type: 'story', title: 'kept', actor: accountId }));

  const failing = {
    async connect() {
      const client = await getPool().connect();
      return {
        query: (sql, ...args) => (sql === 'COMMIT' ? Promise.reject(new Error('connection lost')) : client.query(sql, ...args)),
        release: () => client.release(),
      };
    },
  };
  await assert.rejects(
    mutateReplica(failing, rep, ({ db }) => createTicket(db, { type: 'story', title: 'lost', actor: accountId })), /connection lost/);
  assert.deepEqual(listTickets(rep.db).map((t) => t.title), ['kept']);

  // The next write works, reuses the free number, and matches a fresh load.
  const { value } = await mutateReplica(pool, rep, ({ db }) => createTicket(db, { type: 'story', title: 'next', actor: accountId }));
  assert.match(value.id, /-2$/);
  evictReplica(tenantId, { removeFiles: true });
  const fresh = await ensureReplica(pool, tenantId);
  assert.deepEqual(listTickets(fresh.db).map((t) => t.title).sort(), ['kept', 'next']);
});

test('a write left on disk by a crash is discarded, not saved later', { skip }, async () => {
  const { accountId, tenantId } = await board();
  const rep = await ensureReplica(pool, tenantId);
  createTicket(rep.db, { type: 'story', title: 'never acknowledged', actor: accountId });
  evictReplica(tenantId);
  const reopened = await ensureReplica(pool, tenantId);
  await refreshReplica(pool, reopened);
  assert.deepEqual(listTickets(reopened.db), []);
  assert.ok(!(await pullEvents(pool, tenantId)).events.some((e) => e.kind === 'ticket.create'));
});

test('a replica damaged by a crash is thrown away and fetched again', { skip }, async () => {
  const { tenantId } = await board();
  const rep = await ensureReplica(pool, tenantId);
  await mutateReplica(pool, rep, ({ db }) => createTicket(db, { type: 'story', title: 'Kept' }));
  const dir = join(rep.scopeDir, 'events');
  evictReplica(tenantId);
  writeFileSync(join(dir, readdirSync(dir)[0]), '');
  const again = await ensureReplica(pool, tenantId);
  assert.deepEqual(listTickets(again.db).map((ticket) => ticket.title), ['Kept']);
});
