// Backing up the hosted hub, restoring it somewhere empty, and noticing when
// its database is down.
import test from 'node:test';
import assert from 'node:assert/strict';
import { execFile, execFileSync, spawn } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { gunzipSync, gzipSync } from 'node:zlib';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { promisify } from 'node:util';
import pg from 'pg';

const URL_ = process.env.SCOPE_PG_URL;
const run = promisify(execFile);
const root = new URL('..', import.meta.url).pathname;
let tools = true;
try { execFileSync('pg_dump', ['--version']); execFileSync('psql', ['--version']); } catch { tools = false; }
// In CI a missing tool is a failure, not a reason to skip the backup test.
const skip = !URL_ ? 'SCOPE_PG_URL not set' : !tools && !process.env.CI ? 'pg_dump and psql are not installed' : false;

/** Run fn with the URLs of new, empty databases, then drop them. */
async function withDatabases(names, fn) {
  const admin = new pg.Client({ connectionString: URL_ });
  await admin.connect();
  const made = names.map((n) => `scope_bk_${n}_${process.pid}_${Date.now().toString(36)}`);
  try {
    for (const db of made) await admin.query(`CREATE DATABASE ${db}`);
    await fn(...made.map((db) => { const u = new URL(URL_); u.pathname = `/${db}`; return u.href; }));
  } finally {
    for (const db of made) await admin.query(`DROP DATABASE IF EXISTS ${db} WITH (FORCE)`);
    await admin.end();
  }
}

const script = (name, arg, url) => run(join(root, 'scripts', name), [arg], { env: { ...process.env, SCOPE_PG_URL: url, DATABASE_URL: '', HUB_DB_APP: '' } });

test('a hub backup restores accounts, owners and boards into an empty database', { skip }, async () => {
  const dir = mkdtempSync(join(tmpdir(), 'scope-backup-'));
  try {
    await withDatabases(['live', 'restored', 'broken'], async (live, restored, broken) => {
      // A hub with one board, made in its own process so its pool is its own.
      const seed = `
        const { getPool, closePool } = await import('./src/pg/pool.js');
        const { ensureHostedAuthReady } = await import('./src/auth_hosted/cloud-auth.js');
        const { createProjectBoard } = await import('./src/auth_hosted/tenant-board.js');
        const { ensureReplica, mutateReplica, closeAllReplicas } = await import('./src/auth_hosted/tenant-replica.js');
        const { createTicket } = await import('./src/repo.js');
        const pool = getPool(); await ensureHostedAuthReady();
        const now = new Date().toISOString();
        await pool.query("INSERT INTO accounts (id,email,created_at,updated_at) VALUES ('a1','a@example.test',$1,$1)", [now]);
        const b = await createProjectBoard(pool, { accountId: 'a1', name: 'Garden', key: 'GRDN' });
        const rep = await ensureReplica(pool, b.tenant_id ?? b.tenantId ?? b.id);
        await mutateReplica(pool, rep, () => createTicket(rep.db, { title: "Plant list: it's \\u{1F331}", type: 'story' }, 'a1'));
        closeAllReplicas(); await closePool();`;
      await run(process.execPath, ['--input-type=module', '-e', seed], {
        cwd: root,
        env: { ...process.env, SCOPE_PG_URL: live, DATABASE_URL: '', SCOPE_CLOUD: '1', SCOPE_JWT_SECRET: 'x'.repeat(32), SCOPE_TENANT_DIR: join(dir, 'replicas') },
      });

      const file = join(dir, 'hub.sql.gz');
      await script('backup-hub.sh', file, live);
      const { stdout } = await script('restore-hub.sh', file, restored);
      assert.match(stdout, /1 accounts, 1 boards, 1 tickets/);
      assert.match(stdout, /the restored hub works/);

      // Every row of every table came back.
      const rows = async (url) => {
        const c = new pg.Client({ connectionString: url });
        await c.connect();
        try {
          const names = (await c.query("SELECT table_name AS t FROM information_schema.tables WHERE table_schema='public' ORDER BY 1")).rows;
          const out = {};
          for (const { t } of names) out[t] = (await c.query(`SELECT to_jsonb(x) AS r FROM "${t}" x ORDER BY 1`)).rows;
          return out;
        } finally { await c.end(); }
      };
      const before = await rows(live);
      assert.ok(before.events.length && before.memberships.length);
      assert.deepEqual(await rows(restored), before);

      await assert.rejects(script('restore-hub.sh', file, live), /already has/, 'never overwrites a hub');

      const cut = join(dir, 'cut.sql.gz');
      const sql = gunzipSync(readFileSync(file)).toString();
      writeFileSync(cut, gzipSync(sql.replace(/^COPY public\.memberships [\s\S]*?^\\\.$/m, '')));
      await assert.rejects(script('restore-hub.sh', cut, broken), /1 board\(s\) have no owner/, 'a restore that lost data is reported');
    });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('the hub survives losing its database connections, and /readyz reports it', { skip: !URL_ && 'SCOPE_PG_URL not set' }, async () => {
  await withDatabases(['ready'], async (url) => {
    const admin = new pg.Client({ connectionString: URL_ });
    await admin.connect();
    const name = new URL(url).pathname.slice(1);
    const home = mkdtempSync(join(tmpdir(), 'scope-ready-'));
    const env = { ...process.env, HOME: home, SCOPE_DIR: join(home, '.scope'), SCOPE_PG_URL: url, DATABASE_URL: '', SCOPE_CLOUD: '1', SCOPE_JWT_SECRET: 'x'.repeat(32) };
    await run(process.execPath, ['bin/scope.js', 'init', '--key', 'HUB', '--name', 'Hub'], { cwd: root, env }).catch(() => {});
    const src = `
      const { WorkspaceManager } = await import('./src/workspaces.js');
      const { startServer } = await import('./src/server.js');
      const s = await startServer({ workspaces: new WorkspaceManager(), port: 0, silent: true, quiet: true, discoverable: false, tls: false, cloud: true });
      console.log('PORT ' + s.address().port);`;
    const hub = spawn(process.execPath, ['--input-type=module', '-e', src], { cwd: root, env });
    let exited = false;
    let log = '';
    hub.on('exit', () => { exited = true; });
    hub.stderr.on('data', (d) => { log += d; });
    try {
      const port = await new Promise((resolve, reject) => {
        let out = '';
        hub.stdout.on('data', (d) => { out += d; const m = out.match(/PORT (\d+)/); if (m) resolve(m[1]); });
        hub.on('exit', () => reject(new Error(`hub did not start: ${log}`)));
      });
      const ready = async () => { const r = await fetch(`http://127.0.0.1:${port}/readyz`); return { status: r.status, body: await r.json() }; };
      const until = async (status) => {
        for (let i = 0; i < 50; i++) {
          const r = await ready();
          if (r.status === status) return r.body;
          await new Promise((r2) => setTimeout(r2, 100));
        }
        throw new Error(`never became ${status}: ${log}`);
      };
      assert.equal((await until(200)).db, 'ok');

      await admin.query(`ALTER DATABASE ${name} ALLOW_CONNECTIONS false`);
      await admin.query('SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1', [name]);
      const down = await until(503);
      assert.deepEqual(Object.keys(down).sort(), ['db', 'status', 'uptimeSec', 'version'], 'no database details in a public answer');
      assert.equal((await fetch(`http://127.0.0.1:${port}/healthz`)).status, 200);
      assert.equal(exited, false, `the hub must keep running: ${log}`);

      await admin.query(`ALTER DATABASE ${name} ALLOW_CONNECTIONS true`);
      await until(200);
    } finally {
      hub.kill('SIGKILL');
      await admin.end();
      rmSync(home, { recursive: true, force: true });
    }
  });
});
