import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import pg from 'pg';

import { closePool, pgUrl } from '../src/pg/pool.js';
import { ensureHostedAuthReady } from '../src/auth_hosted/cloud-auth.js';
import { createApiKey } from '../src/auth_hosted/apikeys.js';
import { createProjectBoard } from '../src/auth_hosted/tenant-board.js';
import { removeMembership, setMembership, upsertAccount } from '../src/auth_hosted/membership.js';
import { mintAccessToken } from '../src/auth_hosted/sessions.js';
import { closeAllReplicas } from '../src/auth_hosted/tenant-replica.js';
import { OPERATIONS } from '../src/operations.js';
import { ACCOUNT_TOOLS } from '../src/mcp/account-tools.js';
import { callHubTool } from '../src/mcp/hub-client.js';
import { WorkspaceManager } from '../src/workspaces.js';
import { startServer } from '../src/server.js';

/** SCP-356: the hosted MCP endpoint and the sign-in that apps use to reach it. */
process.env.SCOPE_PG_URL ||= 'postgres://scope:scope@localhost:5433/scope_test';
process.env.SCOPE_JWT_SECRET ||= 'scope-test-jwt-secret-9f3a7c1e2b8d4506';
const tenantDir = mkdtempSync(join(tmpdir(), 'scope-mcp-'));
process.env.SCOPE_TENANT_DIR = tenantDir;

let skip = false;
try {
  const c = new pg.Client({ connectionString: pgUrl(), connectionTimeoutMillis: 1500 });
  await c.connect(); await c.end();
} catch { skip = 'no Postgres reachable (run: docker compose up -d)'; }

let pool;
let base;
if (!skip) {
  pool = await ensureHostedAuthReady();
  const server = await startServer({ workspaces: new WorkspaceManager(), port: 0, silent: true, quiet: true, discoverable: false, tls: false, cloud: true });
  base = `http://127.0.0.1:${server.address().port}`;
  test.after(async () => {
    await new Promise((done) => { server.close(done); server.closeAllConnections(); });
    closeAllReplicas(); await closePool(); rmSync(tenantDir, { recursive: true, force: true });
  });
}

let counter = 0;
const uniq = (name) => `${name}_${process.pid}_${Date.now()}_${counter += 1}`;
const account = () => upsertAccount(pool, { email: `${uniq('a')}@t.test`, provider: 'github', providerSub: uniq('a') });
const board = (accountId, name) => createProjectBoard(pool, { accountId, name });
const keyFor = async (accountId) => (await createApiKey(pool, { accountId, name: 't' })).plaintext;

function post(token, message, headers = {}) {
  return fetch(`${base}/mcp`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json, text/event-stream', ...(token ? { Authorization: `Bearer ${token}` } : {}), ...headers },
    body: JSON.stringify({ jsonrpc: '2.0', id: 1, ...message }),
  });
}
async function tool(token, name, args = {}) {
  const res = await post(token, { method: 'tools/call', params: { name, arguments: args } });
  const body = await res.json();
  return { status: res.status, headers: res.headers, error: body.error, ...body.result, data: body.result?.structuredContent };
}

test('the endpoint says how to sign in, and refuses cookies, sessions and foreign sites', { skip }, async () => {
  const accountId = await account();
  const session = mintAccessToken({ sub: accountId });
  for (const headers of [{}, { Authorization: `Bearer ${session}` }, { Cookie: `scope_session=${session}` }, { Authorization: 'Bearer sk_bad.key' }, { Authorization: 'Bearer scope_mcp_nope' }]) {
    const res = await post(null, { method: 'tools/list' }, headers);
    assert.equal(res.status, 401);
    assert.match(res.headers.get('www-authenticate'), /resource_metadata="http:\/\/127\.0\.0\.1:\d+\/\.well-known\/oauth-protected-resource\/mcp"/);
  }
  const key = await keyFor(accountId);
  assert.equal((await post(key, { method: 'tools/list' }, { Origin: 'https://evil.example' })).status, 403);
  assert.equal((await fetch(`${base}/mcp`, { headers: { Authorization: `Bearer ${key}` } })).status, 405);

  const resource = await (await fetch(`${base}/.well-known/oauth-protected-resource/mcp`)).json();
  assert.equal(resource.resource, `${base}/mcp`);
  const metadata = await (await fetch(`${resource.authorization_servers[0]}/.well-known/oauth-authorization-server`)).json();
  assert.equal(metadata.issuer, base);
  assert.deepEqual(metadata.code_challenge_methods_supported, ['S256']);
});

test('it speaks to both old and new clients', { skip }, async () => {
  const key = await keyFor(await account());
  const init = await (await post(key, { method: 'initialize', params: { protocolVersion: '2025-06-18', capabilities: {} } })).json();
  assert.equal(init.result.protocolVersion, '2025-06-18');
  const note = await fetch(`${base}/mcp`, { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${key}` }, body: '{"jsonrpc":"2.0","method":"notifications/initialized"}' });
  assert.equal(note.status, 202);

  const _meta = { 'io.modelcontextprotocol/protocolVersion': '2026-07-28', 'io.modelcontextprotocol/clientCapabilities': {} };
  const modern = (method, params, headers) => post(key, { method, params: { ...params, _meta } }, { 'MCP-Protocol-Version': '2026-07-28', 'Mcp-Method': method, ...headers });
  assert.equal((await modern('server/discover')).status, 200);
  assert.equal((await (await modern('tools/call', { name: 'scope_boards' }, { 'Mcp-Name': '=?base64?c2NvcGVfYm9hcmRz?=' })).json()).result.resultType, 'complete');
  const wrongName = await modern('tools/call', { name: 'scope_boards' }, { 'Mcp-Name': 'scope_board' });
  assert.equal(wrongName.status, 400);
  assert.equal((await wrongName.json()).error.code, -32020);
  assert.equal((await modern('initialize')).status, 404);
  const old = await post(key, { method: 'tools/list' }, { 'MCP-Protocol-Version': '1999-01-01' });
  assert.equal(old.status, 400);
  assert.equal((await old.json()).error.code, -32022);
});

test('every board operation and account command is offered, and writes must name a board', { skip }, async () => {
  const { result } = await (await post(await keyFor(await account()), { method: 'tools/list' })).json();
  const names = new Set(result.tools.map((item) => item.name));
  for (const { name } of [...OPERATIONS, ...ACCOUNT_TOOLS]) assert.ok(names.has(`scope_${name}`), name);
  for (const op of OPERATIONS) {
    const { inputSchema } = result.tools.find((item) => item.name === `scope_${op.name}`);
    assert.equal(!!inputSchema.required?.includes('board'), !!op.write, op.name);
  }
});

test('work on boards: selection, isolation, roles, attribution and retries', { skip }, async () => {
  const [owner, stranger] = [await account(), await account()];
  const one = await board(owner, 'First Board');
  const key = await keyFor(owner);
  assert.deepEqual((await tool(key, 'scope_ticket_list')).data.items, [], 'a single board needs no name for reads');
  assert.equal((await tool(key, 'scope_ticket_create', { title: 'x' })).data.error.code, 'BOARD_REQUIRED');
  const two = await board(owner, 'Second Board');
  assert.equal((await tool(key, 'scope_ticket_list')).data.error.code, 'BOARD_REQUIRED');

  const create = { board: 'fb', title: 'Online work', type: 'story', status: 'todo', by: 'claude', requestId: 'r-1' };
  const made = await tool(key, 'scope_ticket_create', create);
  assert.equal(made.data.id, 'FB-1');
  assert.equal(made.data._scope.id, one.tenantId);
  const again = await tool(key, 'scope_ticket_create', create);
  assert.equal(again.data.id, 'FB-1');
  assert.equal(again.data._scope.replayed, true);
  assert.equal((await tool(key, 'scope_ticket_list', { board: one.tenantId })).data.items.length, 1);
  assert.equal((await tool(key, 'scope_ticket_list', { board: two.tenantId })).data.items.length, 0);

  await tool(key, 'scope_status', { board: 'FB', ids: ['FB-1'], status: 'in_progress', by: 'claude' });
  const [entry] = (await tool(key, 'scope_history', { board: 'FB', id: 'FB-1' })).data.items;
  assert.equal(entry.changed_by, `claude on behalf of ${owner}`, 'history names the signed-in person and the agent acting for them');

  const strangerKey = await keyFor(stranger);
  for (const name of ['scope_ticket_list', 'scope_alias_list']) {
    assert.equal((await tool(strangerKey, name, { board: one.tenantId })).data.error.code, 'NOT_FOUND');
  }
  await setMembership(pool, { tenantId: one.tenantId, accountId: stranger, role: 'viewer' });
  assert.equal((await tool(strangerKey, 'scope_ticket_show', { board: 'FB', id: 'FB-1' })).data.title, 'Online work');
  assert.equal((await tool(strangerKey, 'scope_comment', { board: 'FB', id: 'FB-1', body: 'x' })).data.error.code, 'FORBIDDEN_ROLE');
  await removeMembership(pool, { tenantId: one.tenantId, accountId: stranger });
  assert.equal((await tool(strangerKey, 'scope_ticket_list', { board: 'FB' })).data.error.code, 'NOT_FOUND', 'removal takes effect at once');

  const viaClient = await callHubTool({ url: base, token: key }, 'scope_ticket_list', { board: 'FB', full: true });
  assert.ok(Array.isArray(viaClient.data) && 'description' in viaClient.data[0]);
  await assert.rejects(callHubTool({ url: base, token: key }, 'scope_ticket_show', { board: 'FB', id: 'FB-9' }), { code: 'NOT_FOUND' });
  await assert.rejects(callHubTool({ url: base, token: 'sk_no.pe' }, 'scope_boards'), { code: 'UNAUTHORIZED' });
});

/* --------------------------------- sign-in -------------------------------- */

const verifier = randomBytes(32).toString('base64url');
const challenge = createHash('sha256').update(verifier).digest('base64url');
const redirect = 'http://localhost:9999/callback';
const formPost = (path, fields, headers = {}) => fetch(`${base}${path}`, { method: 'POST', redirect: 'manual', headers, body: new URLSearchParams(fields) });
const register = async (uris = ['http://localhost/callback']) => (await (await fetch(`${base}/oauth/register`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ client_name: '<b>App</b>', redirect_uris: uris }),
})).json()).client_id;
const authorizeUrl = (clientId, extra = {}) => `${base}/oauth/authorize?${new URLSearchParams({
  client_id: clientId, redirect_uri: redirect, response_type: 'code', code_challenge: challenge, code_challenge_method: 'S256', state: 's&1', resource: `${base}/mcp`, ...extra,
})}`;

async function approve(accountId, clientId, { board: only = '', decision = 'approve', ...extra } = {}) {
  const Cookie = `scope_session=${mintAccessToken({ sub: accountId })}`;
  const html = await (await fetch(authorizeUrl(clientId, extra), { headers: { Cookie } })).text();
  const fields = Object.fromEntries([...html.matchAll(/type="hidden" name="(\w+)" value="([^"]*)"/g)].map(([, name, value]) => [name, value.replaceAll('&amp;', '&')]));
  const res = await formPost('/oauth/authorize', { ...fields, board: only, decision }, { Cookie });
  return { html, fields, res, back: res.headers.get('location') && new URL(res.headers.get('location')) };
}
async function connect(accountId, options) {
  const clientId = await register();
  const { back } = await approve(accountId, clientId, options);
  const redeemCode = (fields = {}) => formPost('/oauth/token', { grant_type: 'authorization_code', client_id: clientId, code: back.searchParams.get('code'), code_verifier: verifier, redirect_uri: redirect, ...fields });
  return { clientId, back, redeemCode };
}

test('an app connects with approval, refreshes, and stops working when revoked', { skip }, async () => {
  const accountId = await account();
  await board(accountId, 'Mine');
  const { clientId, back, redeemCode } = await connect(accountId);
  assert.equal(back.origin + back.pathname, redirect);
  assert.equal(back.searchParams.get('state'), 's&1');
  assert.equal(back.searchParams.get('iss'), base);

  assert.equal((await redeemCode({ code_verifier: 'wrong'.repeat(9) })).status, 400);
  assert.equal((await redeemCode({ redirect_uri: 'http://localhost:1/callback' })).status, 400);
  assert.equal((await redeemCode({ client_id: 'other' })).status, 400);
  const tokens = await (await redeemCode()).json();
  assert.equal(tokens.scope, 'read write');
  assert.equal((await tool(tokens.access_token, 'scope_boards')).data.items.length, 1);
  assert.equal((await fetch(`${base}/api/projects`, { headers: { Authorization: `Bearer ${tokens.access_token}` } })).status, 401, 'an app token does not open the rest of the API');

  const admin = await tool(tokens.access_token, 'scope_apikey_create', { name: 'sneaky' });
  assert.equal(admin.status, 403);
  assert.match(admin.headers.get('www-authenticate'), /insufficient_scope.*scope="read write admin"/);

  const refresh = (token) => formPost('/oauth/token', { grant_type: 'refresh_token', client_id: clientId, refresh_token: token });
  const next = await (await refresh(tokens.refresh_token)).json();
  assert.equal((await refresh(tokens.refresh_token)).status, 200, 'a lost reply can be retried');
  await pool.query("UPDATE oauth_tokens SET used_at = used_at - interval '5 minutes' WHERE used_at IS NOT NULL AND kind='refresh'");
  assert.equal((await refresh(tokens.refresh_token)).status, 400);
  assert.equal((await tool(next.access_token, 'scope_boards')).status, 401, 'reusing an old refresh token ends the connection');
});

test('people can see and end connections; a reused code ends one too', { skip }, async () => {
  const accountId = await account();
  const session = { Authorization: `Bearer ${mintAccessToken({ sub: accountId })}` };
  const first = await connect(accountId);
  const { access_token: token } = await (await first.redeemCode()).json();
  const list = async () => (await fetch(`${base}/auth/connections`, { headers: session })).json();
  const [connection] = await list();
  assert.equal(connection.scope, 'read write');
  const other = { Authorization: `Bearer ${mintAccessToken({ sub: await account() })}` };
  assert.equal((await fetch(`${base}/auth/connections/${connection.id}`, { method: 'DELETE', headers: other })).status, 404);
  assert.equal((await fetch(`${base}/auth/connections/${connection.id}`, { method: 'DELETE', headers: session })).status, 200);
  assert.equal((await tool(token, 'scope_boards')).status, 401);
  assert.deepEqual(await list(), []);

  const second = await connect(accountId);
  const issued = await (await second.redeemCode()).json();
  assert.equal((await second.redeemCode()).status, 400);
  assert.equal((await tool(issued.access_token, 'scope_boards')).status, 401);

  const third = await connect(accountId);
  const last = await (await third.redeemCode()).json();
  assert.equal((await formPost('/oauth/revoke', { token: last.refresh_token, client_id: third.clientId })).status, 200);
  assert.equal((await tool(last.access_token, 'scope_boards')).status, 401);
});

test('limited connections stay limited', { skip }, async () => {
  const accountId = await account();
  const [a, b] = [await board(accountId, 'Alpha'), await board(accountId, 'Beta')];
  const limited = await (await (await connect(accountId, { board: a.tenantId })).redeemCode()).json();
  assert.deepEqual((await tool(limited.access_token, 'scope_boards')).data.items.map((item) => item.id), [a.tenantId]);
  assert.equal((await tool(limited.access_token, 'scope_ticket_list', { board: b.tenantId })).data.error.code, 'NOT_FOUND');
  assert.equal((await tool(limited.access_token, 'scope_board_create', { name: 'C' })).data.error.code, 'FORBIDDEN_ROLE');

  const reader = await (await (await connect(accountId, { scope: 'read' })).redeemCode()).json();
  assert.equal((await tool(reader.access_token, 'scope_ticket_list', { board: a.tenantId })).status, 200);
  assert.equal((await tool(reader.access_token, 'scope_ticket_create', { board: a.tenantId, title: 'x' })).status, 403);

  const admin = await (await (await connect(accountId, { scope: 'admin' })).redeemCode()).json();
  assert.equal(admin.scope, 'read write admin');
  assert.match((await tool(admin.access_token, 'scope_apikey_create', { name: 'ci' })).data.key, /^sk_/);
});

test('the approval page cannot be tricked', { skip }, async () => {
  const accountId = await account();
  const clientId = await register();
  const { html, fields, res } = await approve(accountId, clientId, { decision: 'deny' });
  assert.equal(new URL(res.headers.get('location')).searchParams.get('error'), 'access_denied');
  assert.ok(!html.includes('<b>App</b>') && html.includes('localhost:9999'));

  const Cookie = `scope_session=${mintAccessToken({ sub: accountId })}`;
  const forged = await formPost('/oauth/authorize', { ...fields, scope: 'read write admin', decision: 'approve' }, { Cookie });
  assert.equal(forged.status, 400, 'the approved permissions cannot be changed after the page is shown');
  const cross = await formPost('/oauth/authorize', { ...fields, decision: 'approve' }, { Cookie, 'Sec-Fetch-Site': 'cross-site' });
  assert.equal(cross.status, 403);
  const elsewhere = await formPost('/oauth/authorize', { ...fields, decision: 'approve' }, { Cookie: `scope_session=${mintAccessToken({ sub: await account() })}` });
  assert.equal(elsewhere.status, 400);

  const get = (url, headers = { Cookie }) => fetch(url, { redirect: 'manual', headers });
  const badRedirect = await get(authorizeUrl(clientId, { redirect_uri: 'https://evil.example/cb' }));
  assert.equal(badRedirect.status, 400);
  assert.equal(badRedirect.headers.get('location'), null);
  assert.equal((await get(authorizeUrl('client_unknown'))).status, 400);
  const noPkce = await get(authorizeUrl(clientId, { code_challenge_method: 'plain' }));
  assert.equal(new URL(noPkce.headers.get('location')).searchParams.get('error'), 'invalid_request');
  const wrongResource = await get(authorizeUrl(clientId, { resource: 'https://other.example/mcp' }));
  assert.equal(new URL(wrongResource.headers.get('location')).searchParams.get('error'), 'invalid_target');

  const page = await get(authorizeUrl(clientId));
  assert.match(page.headers.get('content-security-policy'), /form-action 'self' http:\/\/localhost:9999$/);
  const signedOut = await get(authorizeUrl(clientId), {});
  assert.equal(signedOut.headers.get('location'), '/auth/login');
  assert.match(signedOut.headers.get('set-cookie'), /scope_return=%2Foauth%2Fauthorize/);
  for (const uris of [['http://evil.example/cb'], ['javascript:alert(1)'], []]) {
    const res = await fetch(`${base}/oauth/register`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ redirect_uris: uris }) });
    assert.equal(res.status, 400);
  }
});
