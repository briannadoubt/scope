/**
 * Storage for connected apps (SCP-356): grants, codes and tokens.
 *
 * Tokens are random strings, not JWTs, for two reasons: revoking a grant takes
 * effect on the next request, and an app's token can never be mistaken for a
 * website session, which would reach far more than the app was approved for.
 */
import { createHash, randomBytes } from 'node:crypto';

export const SCOPES = Object.freeze(['read', 'write', 'admin']);
export const ACCESS_TTL_S = 3600;
const REFRESH_TTL_S = 90 * 86400;
const CODE_TTL_S = 300;
/** A refresh whose reply was lost may be retried this soon after without looking like theft. */
const REFRESH_RETRY_S = 60;
const TOKEN_PREFIX = 'scope_mcp_';

const hash = (token) => createHash('sha256').update(token).digest('hex');
const secret = (prefix) => `${prefix}${randomBytes(32).toString('base64url')}`;

export const isAppToken = (token) => token.startsWith(TOKEN_PREFIX);

async function transaction(pool, fn) {
  const client = await pool.connect();
  try {
    await client.query('BEGIN');
    const result = await fn(client);
    await client.query('COMMIT');
    return result;
  } catch (error) {
    await client.query('ROLLBACK').catch(() => {});
    throw error;
  } finally {
    client.release();
  }
}

async function insertToken(db, { token, grantId, kind, ttl, redirectUri = null, codeChallenge = null }) {
  await db.query(
    `INSERT INTO oauth_tokens (token_hash, grant_id, kind, redirect_uri, code_challenge, expires_at)
     VALUES ($1,$2,$3,$4,$5, now() + make_interval(secs => $6))`,
    [hash(token), grantId, kind, redirectUri, codeChallenge, ttl],
  );
}

export async function registerClient(pool, { name, redirectUris }) {
  const id = `client_${randomBytes(16).toString('hex')}`;
  // Anyone can register, so forget registrations that were never used.
  await pool.query(
    `DELETE FROM oauth_clients c WHERE created_at < now() - interval '1 day'
       AND NOT EXISTS (SELECT 1 FROM oauth_grants g WHERE g.client_id = c.id)`,
  );
  await pool.query('INSERT INTO oauth_clients (id, name, redirect_uris) VALUES ($1,$2,$3)', [id, name, JSON.stringify(redirectUris)]);
  return id;
}

export async function getRegisteredClient(pool, id) {
  const row = (await pool.query('SELECT id, name, redirect_uris FROM oauth_clients WHERE id=$1', [id])).rows[0];
  return row ? { id: row.id, name: row.name, redirectUris: row.redirect_uris } : null;
}

/** Record an approval and return its one-time code. */
export function createGrant(pool, { accountId, client, scope, tenantId, redirectUri, codeChallenge }) {
  return transaction(pool, async (db) => {
    const grantId = `grant_${randomBytes(12).toString('hex')}`;
    const code = secret('code_');
    await db.query('DELETE FROM oauth_tokens WHERE expires_at < now() - interval \'1 day\'');
    await db.query(
      'INSERT INTO oauth_grants (id, account_id, client_id, client_name, scope, tenant_id) VALUES ($1,$2,$3,$4,$5,$6)',
      [grantId, accountId, client.id, client.name, scope, tenantId],
    );
    await insertToken(db, { token: code, grantId, kind: 'code', ttl: CODE_TTL_S, redirectUri, codeChallenge });
    return code;
  });
}

async function issueTokens(db, grant) {
  const access = secret(TOKEN_PREFIX);
  const refresh = secret('refresh_');
  await insertToken(db, { token: access, grantId: grant.id, kind: 'access', ttl: ACCESS_TTL_S });
  await insertToken(db, { token: refresh, grantId: grant.id, kind: 'refresh', ttl: REFRESH_TTL_S });
  return { access_token: access, token_type: 'Bearer', expires_in: ACCESS_TTL_S, refresh_token: refresh, scope: grant.scope };
}

/**
 * Swap a code or refresh token for new tokens. Returns null when it is not
 * valid. Using one a second time means it leaked, so that ends the whole grant.
 */
export function redeem(pool, { token, kind, clientId, check = () => true }) {
  return transaction(pool, async (db) => {
    const row = (await db.query(
      `SELECT t.redirect_uri, t.code_challenge, t.used_at, t.expires_at > now() AS live,
              t.used_at > now() - make_interval(secs => $3) AS just_used,
              g.id, g.scope, g.client_id, g.revoked_at
         FROM oauth_tokens t JOIN oauth_grants g ON g.id = t.grant_id
        WHERE t.token_hash=$1 AND t.kind=$2 FOR UPDATE`,
      [hash(token), kind, REFRESH_RETRY_S],
    )).rows[0];
    if (!row || row.client_id !== clientId || row.revoked_at || !row.live) return null;
    if (row.used_at && !(kind === 'refresh' && row.just_used)) {
      await db.query('UPDATE oauth_grants SET revoked_at=now() WHERE id=$1', [row.id]);
      return null;
    }
    if (!check({ redirectUri: row.redirect_uri, codeChallenge: row.code_challenge })) return null;
    if (!row.used_at) await db.query('UPDATE oauth_tokens SET used_at=now() WHERE token_hash=$1', [hash(token)]);
    return issueTokens(db, row);
  });
}

/** Who an access token acts for, or null. */
export async function authenticateAppToken(pool, token) {
  const row = (await pool.query(
    `SELECT g.id, g.account_id, g.scope, g.tenant_id, g.last_used_at
       FROM oauth_tokens t JOIN oauth_grants g ON g.id = t.grant_id
      WHERE t.token_hash=$1 AND t.kind='access' AND t.expires_at > now() AND g.revoked_at IS NULL`,
    [hash(token)],
  )).rows[0];
  if (!row) return null;
  if (!row.last_used_at || Date.now() - row.last_used_at > 60_000) {
    pool.query('UPDATE oauth_grants SET last_used_at=now() WHERE id=$1', [row.id]).catch(() => {});
  }
  return { accountId: row.account_id, scopes: row.scope.split(' '), restrictedTo: row.tenant_id };
}

/** End the grant that a token belongs to. */
export async function revokeByToken(pool, token, clientId) {
  await pool.query(
    `UPDATE oauth_grants SET revoked_at=now() WHERE revoked_at IS NULL AND client_id=$2
        AND id=(SELECT grant_id FROM oauth_tokens WHERE token_hash=$1)`,
    [hash(token), clientId],
  );
}

export async function revokeGrant(pool, id, { accountId }) {
  const { rowCount } = await pool.query(
    'UPDATE oauth_grants SET revoked_at=now() WHERE id=$1 AND account_id=$2 AND revoked_at IS NULL', [id, accountId],
  );
  return rowCount > 0;
}

/** Apps with a working connection to this account. */
export async function listGrants(pool, accountId) {
  return (await pool.query(
    `SELECT g.id, g.client_name AS name, g.scope, g.tenant_id AS board, p.name AS board_name, g.created_at, g.last_used_at
       FROM oauth_grants g LEFT JOIN projects p ON p.tenant_id = g.tenant_id
      WHERE g.account_id=$1 AND g.revoked_at IS NULL
        AND EXISTS (SELECT 1 FROM oauth_tokens t WHERE t.grant_id = g.id AND t.kind <> 'code' AND t.expires_at > now())
      ORDER BY g.created_at`, [accountId],
  )).rows;
}
