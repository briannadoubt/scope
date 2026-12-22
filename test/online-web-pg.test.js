import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn, execFile } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { promisify } from 'node:util';
import pg from 'pg';

import { closePool, pgUrl } from '../src/pg/pool.js';
import { ensureHostedAuthReady } from '../src/auth_hosted/cloud-auth.js';
import { createApiKey } from '../src/auth_hosted/apikeys.js';
import { upsertAccount } from '../src/auth_hosted/membership.js';

/** SCP-360: the web UI's server with local and online boards side by side. */
process.env.SCOPE_PG_URL ||= 'postgres://scope:scope@localhost:5433/scope_test';
process.env.SCOPE_JWT_SECRET ||= 'scope-test-jwt-secret-9f3a7c1e2b8d4506';
const root = mkdtempSync(join(tmpdir(), 'scope-online-web-'));
const run = promisify(execFile);

let skip = false;
try {
  const c = new pg.Client({ connectionString: pgUrl(), connectionTimeoutMillis: 1500 });
  await c.connect(); await c.end();
} catch { skip = 'no Postgres reachable (run: docker compose up -d)'; }

const children = new Set();
async function start(file, args = [], env = process.env) {
  const child = spawn(process.execPath, [resolve('test', file), ...args], { env, stdio: ['pipe', 'pipe', 'inherit'] });
  children.add(child);
  const [url] = await new Promise((done, fail) => {
    createInterface({ input: child.stdout }).once('line', (line) => done([line]));
    child.once('exit', (code) => fail(new Error(`${file} exited ${code}`)));
  });
  return { url, stop: () => new Promise((done) => { children.delete(child); child.once('exit', done); child.stdin.end(); }) };
}

let pool; let hub;
if (!skip) {
  pool = await ensureHostedAuthReady();
  hub = await start('fixtures-hosted-hub.mjs');
}
test.after(async () => {
  for (const child of children) child.stdin.end();
  if (pool) await closePool();
  rmSync(root, { recursive: true, force: true });
});

async function until(what, check) {
  const end = Date.now() + 15_000;
  for (;;) {
    const value = await check();
    if (value) return value;
    if (Date.now() > end) assert.fail(`timed out waiting for ${what}`);
    await new Promise((done) => setTimeout(done, 50));
  }
}

let counter = 0;
async function computer({ signedIn = true, hubUrl = hub.url } = {}) {
  const sub = `web_${process.pid}_${Date.now()}_${counter += 1}`;
  const accountId = await upsertAccount(pool, { email: `${sub}@t.test`, provider: 'github', providerSub: sub });
  const { plaintext: key } = await createApiKey(pool, { accountId, name: 't' });
  const home = join(root, sub);
  mkdirSync(join(home, '.scope-hub'), { recursive: true });
  const signIn = () => writeFileSync(join(home, '.scope-hub/credentials.json'), JSON.stringify({ [hubUrl]: { key } }));
  if (signedIn) signIn();
  const env = { ...process.env, HOME: home, NO_COLOR: '1', SCOPE_REMOTE: hubUrl };
  for (const name of ['SCOPE_DIR', 'SCOPE_PROJECT', 'SCOPE_MODEL', 'SCOPE_API_KEY', 'SCOPE_TOKEN']) delete env[name];
  const folder = (name) => { const dir = join(home, name); mkdirSync(dir, { recursive: true }); return dir; };
  const scope = async (cwd, ...args) => {
    const { SCOPE_REMOTE, ...rest } = env;
    return JSON.parse((await run(process.execPath, [resolve('bin/scope.js'), '--json', ...args], { cwd, env: rest })).stdout).data;
  };
  const open = async (...dirs) => {
    const server = await start('fixtures-local-hub.mjs', dirs.map((dir) => join(dir, '.scope')), env);
    const call = async (path, { board, method, body } = {}) => {
      const res = await fetch(server.url + path, {
        method: method ?? (body ? 'POST' : 'GET'),
        headers: { 'Content-Type': 'application/json', ...(board ? { 'X-Scope-Workspace': board } : {}) },
        body: body && JSON.stringify(body),
      });
      const text = await res.text();
      let data; try { data = JSON.parse(text); } catch { data = text; }
      return { status: res.status, data, headers: res.headers };
    };
    const boards = async () => (await call('/api/workspaces')).data;
    return { ...server, call, boards };
  };
  return { key, accountId, folder, scope, open, signIn };
}

test('local and online boards work side by side, and online ones update live', { skip }, async () => {
  const me = await computer();
  const ui = await me.open();
  const local = await ui.call('/api/boards', { body: { folder: me.folder('here'), name: 'Here', key: 'HERE' } });
  assert.equal(local.status, 201, JSON.stringify(local.data));
  assert.equal(local.data.kind, 'local');
  const dir = me.folder('there');
  const online = await ui.call('/api/boards', { body: { kind: 'online', url: hub.url, folder: dir, name: 'There', key: 'THR' } });
  assert.equal(online.status, 201, JSON.stringify(online.data));
  const listed = await until('the online board to connect', async () => {
    const list = await ui.boards();
    return list.find((w) => w.online?.status === 'connected') && list;
  });
  assert.deepEqual(listed.map((w) => [w.kind, w.key, w.name, w.role ?? null]), [['local', 'HERE', 'Here', null], ['online', 'THR', 'There', 'owner']]);
  assert.ok(!JSON.stringify(listed).includes(me.key), 'the sign-in never reaches the browser');
  assert.deepEqual((await ui.call('/api/boards/online')).data.boards.map((b) => b.key), ['THR']);

  const board = online.data.id;
  const stream = await fetch(`${ui.url}/events?workspace=${board}`);
  let events = '';
  (async () => { for await (const chunk of stream.body) events += Buffer.from(chunk); })().catch(() => {});

  const made = await ui.call('/api/tickets', { board, body: { type: 'story', title: 'From the page' } });
  assert.equal(made.status, 201, JSON.stringify(made.data));
  assert.equal((await me.scope(dir, 'ticket', 'show', 'THR-1')).title, 'From the page');
  await until('the first change to arrive', () => events.includes('event: change'));
  events = '';
  await me.scope(dir, 'ticket', 'create', 'From the terminal');
  await until('a change made elsewhere to arrive', () => events.includes(`"workspace":"${board}"`));
  const shown = (await ui.call('/api/board', { board })).data;
  assert.equal(Object.values(shown.buckets).flat().length, 2);
  assert.equal((await ui.call('/api/tickets', { board: local.data.id })).data.length, 0);
  assert.equal((await ui.call('/api/tickets/THR-9', { board })).status, 404);

  // Artifacts come from another computer, so they stay boxed in.
  const artifact = await ui.call('/api/tickets/THR-1/artifacts', { board, body: { name: 'a.html', content: '<!doctype html><html><body>hi</body></html>' } });
  assert.equal(artifact.status, 201, JSON.stringify(artifact.data));
  const page = await ui.call(`/api/tickets/THR-1/artifacts/${artifact.data.id}/content?workspace=${board}`);
  assert.match(page.data, /hi/);
  assert.match(page.headers.get('content-security-policy'), /^sandbox allow-scripts; default-src 'none'/);

  // Board settings, sharing and connected apps act on the online board.
  const { columns } = (await ui.call('/api/board', { board })).data;
  if (columns) assert.equal((await ui.call(`/api/workspaces/${board}`, { board, method: 'PATCH', body: { columns } })).status, 200);
  const renamed = await ui.call(`/api/workspaces/${board}`, { method: 'PATCH', body: { description: 'About' } });
  assert.equal(renamed.status, 200, JSON.stringify(renamed.data));
  const { project } = listed[1].online;
  assert.equal((await ui.call(`/api/projects/${project}/members`, { board })).data.length, 1);
  assert.equal((await ui.call(`/api/projects/${project}`, { board, method: 'PATCH', body: { name: 'Renamed' } })).status, 200);
  await until('the new name', async () => (await ui.boards())[1].name === 'Renamed');
  assert.deepEqual((await ui.call('/auth/connections', { board })).data, []);
  assert.ok(!existsSync(join(dir, '.scope/scope.db')) && !existsSync(join(dir, '.scope/events')), 'nothing is kept locally');
  await ui.stop();
});

test('signed out, no access and offline are told apart, and leave local boards alone', { skip }, async () => {
  const own = await start('fixtures-hosted-hub.mjs');
  const me = await computer({ hubUrl: own.url });
  const local = me.folder('local'); await me.scope(local, 'init', '--key', 'LOC');
  const online = me.folder('online');
  await me.scope(online, 'init', '--online', '--remote', own.url, '--key', 'ONL', '--name', 'Online');
  const other = await computer({ hubUrl: own.url, signedIn: false });
  const theirs = other.folder('online');
  mkdirSync(join(theirs, '.scope'));
  writeFileSync(join(theirs, '.scope/remote.json'), readFileSync(join(online, '.scope/remote.json')));

  const status = (ui) => async () => (await ui.boards()).find((w) => w.online)?.online.status;
  const uiOther = await other.open(theirs);
  await until('signed out', async () => (await status(uiOther)()) === 'signed_out');
  const refused = await uiOther.call('/api/board');
  assert.deepEqual([refused.status, refused.data.code], [401, 'HUB_SIGNED_OUT']);
  other.signIn(); // `scope auth login` in a terminal, with the page open
  await until('no access', async () => (await status(uiOther)()) === 'no_access');
  assert.equal((await uiOther.call('/api/board')).status, 404);

  const ui = await me.open(online, local); // the online board is the first one
  await until('connected', async () => (await status(ui)()) === 'connected');
  await own.stop();
  await until('offline', async () => (await status(ui)()) === 'offline');
  const [first, second] = await ui.boards();
  assert.equal(first.name, 'Online', 'its name is still shown');
  assert.equal((await ui.call('/api/board', { board: first.id })).data.code, 'HUB_UNREACHABLE');
  assert.equal((await ui.call('/api/tickets', { board: second.id, body: { type: 'story', title: 'Fine' } })).status, 201);
  assert.equal((await ui.call('/api/meta')).status, 200);
  await ui.stop(); await uiOther.stop();
});

test('a running server follows a board that moves, and stops using the old copy', { skip }, async () => {
  const me = await computer();
  const dir = me.folder('repo');
  await me.scope(dir, 'init', '--key', 'MOV', '--name', 'Mover');
  await me.scope(dir, 'ticket', 'create', 'One');
  const ui = await me.open(dir);
  const [{ id: board }] = await ui.boards();
  await me.scope(dir, 'move', 'online', '--remote', hub.url);
  await until('the server to notice', async () => (await ui.boards())[0].online?.status === 'connected');
  assert.equal((await ui.call('/api/tickets', { board, body: { type: 'story', title: 'Two' } })).status, 201);
  assert.equal((await me.scope(dir, 'ticket', 'list')).length, 2);
  await me.scope(dir, 'move', 'local');
  await until('the server to notice again', async () => (await ui.boards())[0].kind === 'local');
  assert.equal((await ui.call('/api/tickets', { board })).data.length, 2);
  await ui.stop();
});
