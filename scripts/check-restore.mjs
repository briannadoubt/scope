#!/usr/bin/env node
// Prove a restored hub database works: every board has an owner, and every
// board rebuilds from its events alone. Prints counts only, never contents,
// because this runs in public CI logs. Exits 1 if anything is wrong.
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const scratch = mkdtempSync(join(tmpdir(), 'scope-restore-'));
process.env.SCOPE_TENANT_DIR = scratch; // rebuild from nothing, away from real replicas

const { closePool, getPool } = await import('../src/pg/pool.js');
const { closeAllReplicas, ensureReplica } = await import('../src/auth_hosted/tenant-replica.js');

const problems = [];
const pool = getPool();
const count = async (sql) => Number((await pool.query(sql)).rows[0].n);
try {
  const events = await count('SELECT count(*) AS n FROM events');
  const accounts = await count('SELECT count(*) AS n FROM accounts');
  const boards = (await pool.query('SELECT tenant_id FROM projects ORDER BY tenant_id')).rows;
  if (!events) problems.push('there are no events');
  if (!accounts) problems.push('there are no accounts');
  if (!boards.length) problems.push('there are no boards');

  const ownerless = await count(`SELECT count(*) AS n FROM projects p WHERE NOT EXISTS
    (SELECT 1 FROM memberships m WHERE m.tenant_id = p.tenant_id AND m.role = 'owner')`);
  if (ownerless) problems.push(`${ownerless} board(s) have no owner`);

  let tickets = 0;
  let failed = 0;
  for (const { tenant_id: id } of boards) {
    try {
      const { db } = await ensureReplica(pool, id);
      tickets += db.prepare('SELECT count(*) AS n FROM tickets').get().n;
    } catch {
      failed += 1;
    }
  }
  if (failed) problems.push(`${failed} board(s) could not be rebuilt from their events`);
  console.log(`[check] ${accounts} accounts, ${boards.length} boards, ${tickets} tickets, ${events} events`);
} catch (err) {
  problems.push(`the database could not be read (${err.code || err.name})`);
} finally {
  closeAllReplicas();
  await closePool();
  rmSync(scratch, { recursive: true, force: true });
}
if (problems.length) {
  for (const p of problems) console.error(`[check] FAILED: ${p}`);
  process.exit(1);
}
console.log('[check] the restored hub works');
