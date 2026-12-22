// A private database for a test file that changes tables or security rules.
// Doing that in the shared one can deadlock with other files' queries.
import pg from 'pg';

/** Create a database, point SCOPE_PG_URL at it, and return a function that drops it. */
export async function useOwnDatabase(label) {
  const shared = process.env.SCOPE_PG_URL;
  const name = `scope_${label}_${process.pid}_${Date.now().toString(36)}`;
  const admin = async (sql) => {
    const c = new pg.Client({ connectionString: shared });
    await c.connect();
    try { await c.query(sql); } finally { await c.end(); }
  };
  await admin(`CREATE DATABASE ${name}`);
  const url = new URL(shared);
  url.pathname = `/${name}`;
  process.env.SCOPE_PG_URL = url.href;
  return () => admin(`DROP DATABASE IF EXISTS ${name} WITH (FORCE)`);
}
