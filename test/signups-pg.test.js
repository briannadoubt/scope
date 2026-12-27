import test from 'node:test';
import assert from 'node:assert/strict';

import { createTempScope } from './helpers.js';
import { WorkspaceManager } from '../src/workspaces.js';
import { startServer } from '../src/server.js';
import { closePool, getPool, pgUrl } from '../src/pg/pool.js';
import { ensureAuthSchema } from '../src/auth_hosted/schema.js';
import { hashInviteCode } from '../src/auth_hosted/invites.js';
import { createProject, listMemberships, upsertAccount } from '../src/auth_hosted/membership.js';
import { signupsOpen } from '../src/auth_hosted/cloud-auth.js';
import pg from 'pg';

process.env.SCOPE_PG_URL ||= 'postgres://scope:scope@localhost:5433/scope_test';
process.env.SCOPE_JWT_SECRET ||= 'scope-test-jwt-secret-9f3a7c1e2b8d4506';
process.env.SCOPE_GITHUB_CLIENT_ID ||= 'test-gh-client-id';
process.env.SCOPE_GITHUB_CLIENT_SECRET ||= 'test-gh-client-secret';
process.env.SCOPE_GITHUB_REDIRECT ||= 'http://localhost/auth/callback';

let available = false;
try {
  const c = new pg.Client({ connectionString: pgUrl(), connectionTimeoutMillis: 1500 });
  await c.connect(); await c.end(); available = true;
} catch { /* skip */ }
const skip = available ? false : 'no Postgres reachable (run: docker compose up -d)';

let counter = Date.now() % 1e9;
const person = () => { counter += 1; return { id: counter, email: `signup+${counter}@scope.test` }; };

/** Sign in through the real routes, with GitHub's three endpoints stubbed. */
async function signIn(base, who, { invite } = {}) {
  const realFetch = globalThis.fetch;
  const login = await realFetch(`${base}/auth/login${invite ? `?invite=${invite}` : ''}`, { redirect: 'manual' });
  const jar = login.headers.getSetCookie().map((c) => c.split(';')[0]).join('; ');
  const state = new URL(login.headers.get('location')).searchParams.get('state');
  const reply = (body) => new Response(JSON.stringify(body), { headers: { 'content-type': 'application/json' } });
  globalThis.fetch = async (input, init) => {
    const url = String(input?.url ?? input);
    if (url === 'https://github.com/login/oauth/access_token') return reply({ access_token: 'x', token_type: 'bearer' });
    if (url === 'https://api.github.com/user') return reply({ id: who.id, login: `u${who.id}`, name: 'Someone' });
    if (url === 'https://api.github.com/user/emails') return reply([{ email: who.email, primary: true, verified: true }]);
    return realFetch(input, init);
  };
  try {
    const res = await realFetch(`${base}/auth/callback?code=c&state=${encodeURIComponent(state)}`,
      { redirect: 'manual', headers: { Cookie: jar } });
    return {
      status: res.status, body: await res.text(),
      signedIn: res.headers.getSetCookie().some((c) => /^scope_session=[^;]/.test(c)),
    };
  } finally { globalThis.fetch = realFetch; }
}

test('SCOPE_SIGNUPS: open by default, and anything unrecognized is closed', (t) => {
  const before = process.env.SCOPE_SIGNUPS;
  t.after(() => { if (before === undefined) delete process.env.SCOPE_SIGNUPS; else process.env.SCOPE_SIGNUPS = before; });
  delete process.env.SCOPE_SIGNUPS; assert.equal(signupsOpen(), true);
  process.env.SCOPE_SIGNUPS = 'open'; assert.equal(signupsOpen(), true);
  for (const value of ['invite', 'INVITE', 'closed', 'opne']) {
    process.env.SCOPE_SIGNUPS = value; assert.equal(signupsOpen(), false, value);
  }
});

test('an invite-only hub', { skip }, async (t) => {
  const before = process.env.SCOPE_SIGNUPS;
  process.env.SCOPE_SIGNUPS = 'invite';
  const pool = getPool();
  await ensureAuthSchema(pool);
  const scope = createTempScope();
  const mgr = new WorkspaceManager();
  const ws = mgr.attach(scope.scopeDir, { persist: false, broadcast: false });
  try { ws.db.close(); } catch {}
  ws.db = scope.db;
  const server = await startServer({ workspaces: mgr, port: 0, silent: true, discoverable: false, tls: false, cloud: true });
  const base = `http://127.0.0.1:${server.address().port}`;
  t.after(async () => {
    if (before === undefined) delete process.env.SCOPE_SIGNUPS; else process.env.SCOPE_SIGNUPS = before;
    await new Promise((r) => server.close(r));
    try { mgr.detach(ws.id, { persist: false, broadcast: false }); } catch {}
    scope.cleanup();
    await closePool();
  });

  const owner = person();
  const ownerId = await upsertAccount(pool, { email: owner.email, provider: 'github', providerSub: String(owner.id) });
  const { tenantId } = await createProject(pool, { name: 'Owned', ownerAccountId: ownerId });
  const accountOf = async (who) => (await pool.query('SELECT id FROM accounts WHERE email=$1', [who.email])).rows[0]?.id;
  const makeInvite = async ({ expired = false, revoked = false } = {}) => {
    counter += 1;
    const code = `code-${counter}`;
    const now = Date.now();
    await pool.query(
      `INSERT INTO invites (id, tenant_id, role, code_hash, created_by, created_at, expires_at, revoked_at)
       VALUES ($1,$2,'member',$3,$4,$5,$6,$7)`,
      [`inv_${counter}`, tenantId, hashInviteCode(code), ownerId, new Date(now).toISOString(),
        new Date(now + (expired ? -1 : 1) * 3600e3).toISOString(), revoked ? new Date(now).toISOString() : null]);
    return code;
  };
  const refused = async (who, options) => {
    const res = await signIn(base, who, options);
    assert.equal(res.status, 403);
    assert.match(res.body, /invite only/i);
    assert.equal(res.signedIn, false);
    assert.equal(await accountOf(who), undefined, 'no account is left behind');
  };

  await t.test('refuses a stranger and saves nothing', () => refused(person()));

  await t.test('refuses made-up, expired and revoked invites', async () => {
    await refused(person(), { invite: 'made-up' });
    await refused(person(), { invite: await makeInvite({ expired: true }) });
    await refused(person(), { invite: await makeInvite({ revoked: true }) });
  });

  await t.test('lets an existing account in', async () => {
    const res = await signIn(base, owner);
    assert.equal(res.status, 302);
    assert.equal(res.signedIn, true);
  });

  await t.test('lets an account with no boards left back in', async () => {
    const who = person();
    await upsertAccount(pool, { email: who.email, provider: 'github', providerSub: String(who.id) });
    assert.equal((await signIn(base, who)).signedIn, true);
  });

  await t.test('lets an invited person in once, on that board only', async () => {
    const invite = await makeInvite();
    const guest = person();
    assert.equal((await signIn(base, guest, { invite })).signedIn, true);
    const boards = await listMemberships(pool, await accountOf(guest));
    assert.deepEqual(boards.map((b) => [b.tenant_id ?? b.tenantId, b.role]), [[tenantId, 'member']]);
    await refused(person(), { invite });
    assert.equal((await signIn(base, guest)).signedIn, true, 'and they can come back later');
  });
});
