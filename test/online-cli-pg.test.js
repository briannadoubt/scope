import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import pg from 'pg';

import { closePool, pgUrl } from '../src/pg/pool.js';
import { ensureHostedAuthReady } from '../src/auth_hosted/cloud-auth.js';
import { createApiKey } from '../src/auth_hosted/apikeys.js';
import { upsertAccount } from '../src/auth_hosted/membership.js';
import { listProjectBoards } from '../src/auth_hosted/tenant-board.js';
import { closeAllReplicas } from '../src/auth_hosted/tenant-replica.js';
import { WorkspaceManager } from '../src/workspaces.js';
import { startServer } from '../src/server.js';
import { ulid } from '../src/ulid.js';

/** SCP-359/360: the CLI on an online board, and moving boards each way. */
process.env.SCOPE_PG_URL ||= 'postgres://scope:scope@localhost:5433/scope_test';
process.env.SCOPE_JWT_SECRET ||= 'scope-test-jwt-secret-9f3a7c1e2b8d4506';
const root = mkdtempSync(join(tmpdir(), 'scope-online-'));
process.env.SCOPE_TENANT_DIR = join(root, 'tenants');
const CLI = resolve('bin/scope.js');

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
    closeAllReplicas(); await closePool(); rmSync(root, { recursive: true, force: true });
  });
}

let counter = 0;
async function person() {
  const sub = `cli_${process.pid}_${Date.now()}_${counter += 1}`;
  const accountId = await upsertAccount(pool, { email: `${sub}@t.test`, provider: 'github', providerSub: sub });
  const { plaintext: key } = await createApiKey(pool, { accountId, name: 't' });
  const home = join(root, sub);
  mkdirSync(join(home, '.scope-hub'), { recursive: true });
  writeFileSync(join(home, '.scope-hub/credentials.json'), JSON.stringify({ [base]: { key } }));
  const env = { ...process.env, HOME: home, NO_COLOR: '1' };
  for (const name of ['SCOPE_DIR', 'SCOPE_REMOTE', 'SCOPE_PROJECT', 'SCOPE_MODEL', 'SCOPE_API_KEY', 'SCOPE_TOKEN']) delete env[name];
  const folder = (name) => {
    const cwd = join(home, name);
    mkdirSync(cwd, { recursive: true });
    const raw = (args, { input = '', env: more } = {}) => new Promise((done) => {
      const child = spawn(process.execPath, [CLI, ...args], { cwd, env: { ...env, ...more } });
      let stdout = ''; let stderr = '';
      child.stdout.on('data', (d) => { stdout += d; }); child.stderr.on('data', (d) => { stderr += d; });
      child.on('close', (code) => done({ code, stdout, stderr }));
      child.stdin.end(input);
    });
    const json = async (args, options) => JSON.parse((await raw(['--json', ...args], options)).stdout);
    const ok = async (args, options) => {
      const reply = await json(args, options);
      assert.equal(reply.ok, true, `${args.join(' ')}: ${JSON.stringify(reply.error)}`);
      return reply.data;
    };
    return { cwd, raw, json, ok, env };
  };
  return { accountId, home, folder };
}

/** The same work, typed the same way, whichever kind of board the folder uses. */
async function work({ ok, raw, cwd }) {
  writeFileSync(join(cwd, 'page.html'), '<!doctype html><html><body>hi</body></html>');
  writeFileSync(join(cwd, 'body.md'), 'From a file, with, commas');
  const seen = {};
  const run = async (name, args, options) => { seen[name] = await ok(args, options); return seen[name]; };
  await run('epic', ['ticket', 'create', 'Big', 'plan', '-t', 'epic', '-p', 'high']);
  await run('story', ['ticket', 'create', 'Story', '--parent', 'WK-1', '-s', 'todo', '--description-file', 'body.md', '--labels', 'a, b', '--by', 'claude']);
  await run('other', ['ticket', 'create', 'Other', '-s', 'todo']);
  await run('batch', ['batch'], { input: JSON.stringify([{ op: 'create', ref: 'x', type: 'bug', title: 'From batch' }, { op: 'comment', id: '$x', body: 'first' }]) });
  await run('edit', ['ticket', 'edit', 'WK-2,WK-3', '--priority', 'urgent']);
  await run('clear', ['ticket', 'edit', 'WK-3', '--labels', '', '--assignee', 'bri']);
  await run('link', ['link', 'add', 'WK-3', 'blocked_by', 'WK-2']);
  await run('comment', ['comment', 'WK-2', 'two', 'words', '--by', 'claude']);
  await run('artifact', ['artifact', 'add', 'WK-2', 'page.html']);
  await run('contract', ['contract', 'set', 'WK-2', '--acceptance', '["works"]', '--capabilities', '["node"]']);
  await run('ready', ['ready', '--capabilities', 'node']);
  const claim = await run('claim', ['claim', 'WK-2', '--agent', 'claude', '--files', 'a.js,b.js', '--capabilities', 'node']);
  await run('renew', ['lease', 'renew', claim.lease.leaseId, '--agent', 'claude']);
  await run('discover', ['discover', 'WK-2', 'fact', 'it', 'works', '--data', '{"n":1}', '--by', 'claude']);
  await run('complete', ['complete', 'WK-2', '--attempt', claim.attempt.attemptId, '--agent', 'claude', '--verification', '[{"command":"npm test","ok":true}]']);
  await run('agent', ['agent', 'register', 'claude:a', '--capabilities', 'node,pg']);
  await run('agent2', ['agent', 'register', 'claude:b']);
  await run('message', ['message', 'send', '--from', 'claude:a', '--to', 'claude:b', '--body', 'hello']);
  await run('inbox', ['message', 'inbox', 'claude:b', '--limit', '5']);
  await run('workspace', ['workspace', 'set', '--description', 'About']);
  for (const [name, args] of Object.entries({
    list: ['ticket', 'list', '--status', 'todo'], search: ['ticket', 'search', 'From', 'batch'], show: ['ticket', 'show', 'WK-2'],
    board: ['board'], epics: ['epic', 'list'], children: ['epic', 'children', 'WK-1'], history: ['history', 'WK-3'],
    workspaceShow: ['workspace', 'show'], context: ['context', 'WK-2'], metrics: ['metrics'],
  })) await run(name, args);
  await run('delete', ['ticket', 'delete', 'WK-4', '-y']);
  assert.match((await raw(['board'])).stdout, /WK-3/);
  assert.match((await raw(['ticket', 'show', 'WK-2'])).stdout, /two words/);
  return seen;
}

/** Replace ids, times and hashes, which differ on every run, with their type. */
const shape = (value, key = '') => {
  if (Array.isArray(value)) return value.map((item) => shape(item, key));
  if (value && typeof value === 'object') return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, shape(v, k)]));
  if (/^(author|actor|changed_by|created_by|resolvedBy|by)$/i.test(key)) return '<who>';
  if (typeof value === 'string' && (/^\d{4}-\d\d-\d\dT/.test(value) || /[0-9A-HJKMNP-TV-Z]{26}/.test(value) || /^[0-9a-f]{12,}$/.test(value))) return `<${typeof value}>`;
  if (key === 'hlc') return '<clock>';
  if (typeof value === 'number' && /(ms|seconds|age|duration|bytes|tokens|budget)$/i.test(key)) return '<number>';
  return value;
};

test('the same commands give the same --json on local and online boards', { skip }, async () => {
  const bri = await person();
  const local = bri.folder('local');
  const online = bri.folder('online');
  await local.ok(['init', '--key', 'WK', '--name', 'Work']);
  const board = await online.ok(['init', '--online', '--remote', base, '--key', 'WK', '--name', 'Work']);
  assert.equal(board.kind, 'online');
  const [here, there] = await Promise.all([work(local), work(online)]);
  for (const name of Object.keys(here)) assert.deepEqual(shape(there[name]), shape(here[name]), name);

  assert.deepEqual(readdirSync(join(online.cwd, '.scope')).sort(), ['.gitignore', 'remote.json'], 'nothing is stored on this computer');
  assert.doesNotMatch(readFileSync(join(online.cwd, '.scope/remote.json'), 'utf8'), /sk_/);

  const once = ['--request-id', 'same', 'ticket', 'create', 'Only once'];
  const [first, second] = [await online.json(once), await online.json(once)];
  assert.equal(second.data.id, first.data.id);
  assert.equal(second.meta.replayed, true);
  const stale = await online.json(['--if-revision', 'sha256:old', 'status', 'WK-3', 'done']);
  assert.equal(stale.error.code, 'STALE_REVISION');
  assert.equal((await online.json(['ticket', 'show', 'WK-99'])).error.code, 'NOT_FOUND');
  assert.equal((await online.json(['ticket', 'list', '--project', 'NOPE'])).ok, false);
  assert.equal((await online.json(['message', 'reply', 'x', '--from', 'a', '--body', 'b', '--artifacts', '{bad'])).error.code, 'INVALID_ARGUMENT');
});

test('an online board fails clearly without a connection or sign-in, and never writes here', { skip }, async () => {
  const bri = await person();
  const { cwd, json, ok } = bri.folder('repo');
  await ok(['init', '--online', '--remote', base, '--name', 'Far']);
  const signedOut = await json(['ticket', 'create', 'x'], { env: { HOME: join(root, 'nobody') } });
  assert.equal(signedOut.error.code, 'UNAUTHORIZED');
  assert.match(signedOut.error.message, /scope auth login/);
  const config = join(cwd, '.scope/remote.json');
  const good = readFileSync(config, 'utf8');
  writeFileSync(config, good.replace(base, 'http://127.0.0.1:9'));
  const offline = await json(['ticket', 'create', 'x'], { env: { SCOPE_API_KEY: 'sk_x.y' } });
  assert.equal(offline.error.code, 'HUB_UNREACHABLE');
  assert.equal(offline.error.retryable, true);
  writeFileSync(config, good);
  for (const args of [['sync'], ['doctor'], ['init', '--force'], ['project', 'list']]) {
    assert.equal((await json(args)).error?.code, 'ONLINE_BOARD', args.join(' '));
  }
  await ok(['remote', 'set', '--url', base]);
  assert.equal(JSON.parse(readFileSync(config, 'utf8')).mode, 'online', 'editing the address does not turn it into a local board');
  assert.deepEqual(readdirSync(join(cwd, '.scope')).sort(), ['.gitignore', 'remote.json']);
});

test('watch follows an online board', { skip }, async () => {
  const bri = await person();
  const { cwd, ok, env } = bri.folder('repo');
  await ok(['init', '--online', '--remote', base, '--name', 'Seen']);
  const child = spawn(process.execPath, [CLI, 'watch'], { cwd, env });
  try {
    let output = '';
    child.stdout.on('data', (chunk) => { output += chunk; });
    await ok(['ticket', 'create', 'Appears']);
    for (let i = 0; i < 100 && !output.includes('Appears'); i += 1) await new Promise((done) => setTimeout(done, 100));
    assert.match(output, /Appears/);
    const ids = output.trim().split('\n').map((line) => JSON.parse(line).data.id);
    assert.equal(new Set(ids).size, ids.length);
  } finally { child.kill(); }
});

test('choosing an existing online board', { skip }, async () => {
  const bri = await person();
  await bri.folder('a').ok(['init', '--online', '--remote', base, '--key', 'AA', '--name', 'One']);
  const other = bri.folder('b');
  assert.equal((await other.ok(['connect', '--online', '--remote', base])).key, 'AA');
  await bri.folder('c').ok(['connect', '--online', '--remote', base, '--new', 'Two', '--key', 'BB']);
  const unsure = await bri.folder('d').json(['connect', '--online', '--remote', base]);
  assert.equal(unsure.error.code, 'BOARD_REQUIRED');
  assert.match(unsure.error.message, /AA "One".*BB "Two"/);
  assert.equal((await bri.folder('e').ok(['connect', '--online', '--remote', base, '--project', 'bb'])).name, 'Two');
  const busy = bri.folder('f');
  await busy.ok(['init', '--key', 'FF']);
  await busy.ok(['ticket', 'create', 'Mine']);
  assert.equal((await busy.json(['connect', '--online', '--remote', base, '--project', 'AA'])).error.code, 'LOCAL_BOARD_EXISTS');
});

test('a board moves online and back with everything intact', { skip }, async () => {
  const bri = await person();
  const repo = bri.folder('repo');
  await repo.ok(['init', '--key', 'WK', '--name', 'Work']);
  await work(repo);
  // More events than a free board may add in a day.
  const { events: log } = (await repo.ok(['events', 'status']));
  const comment = readdirSync(log).map((name) => JSON.parse(readFileSync(join(log, name), 'utf8'))).find((event) => event.kind === 'comment.add' && !event.transactionId);
  for (let i = 0; i < 1100; i += 1) {
    const id = ulid();
    writeFileSync(join(log, `${id}.json`), JSON.stringify({ ...comment, id, actor: 'someone-else', payload: { ...comment.payload, commentId: id, body: `Bulk ${i}` } }));
  }
  const read = async () => ({ all: await repo.ok(['workspace', 'show']), one: await repo.ok(['ticket', 'show', 'WK-2']), history: await repo.ok(['history', 'WK-3']) });
  const before = await read();

  const plan = await repo.ok(['move', 'online', '--remote', base, '--dry-run']);
  assert.equal(plan.dryRun, true);
  assert.ok(plan.events > 1100);
  assert.equal((await listProjectBoards(pool, bri.accountId)).length, 0);
  assert.equal(existsSync(join(repo.cwd, '.scope/remote.json')), false);

  const moved = await repo.ok(['move', 'online', '--remote', base]);
  assert.equal(moved.tickets, before.all.tickets.length);
  assert.ok(existsSync(join(moved.backup, 'events')));
  const after = await read();
  assert.deepEqual(after.all.tickets, before.all.tickets);
  assert.deepEqual(after.one.comments.map((c) => [c.author, c.body]), before.one.comments.map((c) => [c.author, c.body]));
  assert.deepEqual(after.one.artifacts, before.one.artifacts);
  assert.deepEqual(after.one.relations.map((r) => [r.type, r.to_ticket_id]), before.one.relations.map((r) => [r.type, r.to_ticket_id]));
  assert.deepEqual(after.history.map((h) => [h.field, h.new_value, h.changed_by]), before.history.map((h) => [h.field, h.new_value, h.changed_by]));

  const added = await repo.ok(['ticket', 'create', 'Made online']);
  await repo.ok(['move', 'local']);
  assert.equal(existsSync(join(repo.cwd, '.scope/remote.json')), false);
  assert.equal((await repo.ok(['ticket', 'show', added.id])).title, 'Made online');
  assert.equal((await repo.ok(['ticket', 'list'])).length, before.all.tickets.length + 1);
  await repo.ok(['ticket', 'create', 'Local again']);
});

test('a failed move leaves the local board in use and no online board behind', { skip }, async () => {
  const bri = await person();
  const repo = bri.folder('repo');
  await repo.ok(['init', '--key', 'NO', '--name', 'Nope']);
  await repo.ok(['ticket', 'create', 'x', '--by', 'acct_somebodyelse']);
  const failed = await repo.json(['move', 'online', '--remote', base]);
  assert.equal(failed.error.code, 'ACTOR_MISMATCH');
  assert.match(failed.error.message, /still in use/);
  assert.equal((await listProjectBoards(pool, bri.accountId)).length, 0);
  assert.equal((await repo.ok(['ticket', 'list'])).length, 1);
});

test('a folder that used two-way sync moves to the online board it already had', { skip }, async () => {
  const bri = await person();
  const repo = bri.folder('repo');
  await repo.ok(['init', '--key', 'TW', '--name', 'Twoway']);
  await repo.ok(['ticket', 'create', 'Before', '--by', 'bri']);
  await repo.ok(['connect', '--remote', base, '--new', 'Twoway']);
  await repo.ok(['ticket', 'create', 'Not yet synced', '--by', 'bri']);
  await repo.ok(['move', 'online', '--remote', base]);
  assert.equal((await listProjectBoards(pool, bri.accountId)).length, 1);
  assert.deepEqual((await repo.ok(['ticket', 'list'])).map((t) => t.title).sort(), ['Before', 'Not yet synced']);
});
