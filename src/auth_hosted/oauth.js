/**
 * Lets AI clients connect to online boards with the person's approval (SCP-356).
 * This is an OAuth 2.1 server for public clients: PKCE is always required, and
 * there are no client secrets.
 */
import { createHash, createHmac, timingSafeEqual } from 'node:crypto';
import express from 'express';
import { serverError } from '../http-errors.js';
import { SlidingWindowLimiter } from '../quota/ratelimit.js';
import { publicOrigin, redirectToLogin, sessionAccount } from './cloud-auth.js';
import { cleanName, createClientDirectory, isAllowedRedirect, redirectMatches } from './oauth-clients.js';
import { SCOPES, createGrant, redeem, registerClient, revokeByToken } from './oauth-store.js';
import { listProjectBoards } from './tenant-board.js';

const DEFAULT_SCOPE = 'read write';
const MEANING = {
  read: 'Read your boards and tickets',
  write: 'Create and change tickets, and create boards',
  admin: 'Manage your API keys, which give full access to your account',
};

export const resourceUrl = (req) => `${publicOrigin(req)}/mcp`;
export const resourceMetadataUrl = (req) => `${publicOrigin(req)}/.well-known/oauth-protected-resource/mcp`;

const esc = (value) => String(value ?? '').replace(/[&<>"']/g, (c) => (
  { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

const one = (value) => (typeof value === 'string' && value ? value : undefined);

function page(res, status, title, body) {
  res.status(status).type('html').set('Cache-Control', 'no-store').send(`<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>${esc(title)} — Scope</title>
<style>
  body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#0d1117;color:#e6edf3;
    font:16px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Helvetica,Arial,sans-serif}
  main{box-sizing:border-box;width:100%;max-width:460px;margin:24px;padding:32px;border:1px solid #30363d;border-radius:8px;background:#161b22}
  h1{font-size:21px;line-height:1.3;margin:0 0 12px;overflow-wrap:anywhere} p{color:#9da7b3;margin:0 0 16px;overflow-wrap:anywhere} strong{color:#e6edf3}
  ul{margin:0 0 20px;padding-left:20px} label{display:block;margin:0 0 6px}
  select{box-sizing:border-box;width:100%;min-height:44px;padding:8px;margin:0 0 20px;border:1px solid #30363d;border-radius:6px;background:#0d1117;color:inherit;font:inherit}
  .warn{border-left:3px solid #d29922;padding-left:12px;color:#e6edf3}
  .row{display:flex;gap:12px} button{flex:1;min-height:44px;border-radius:6px;border:1px solid #30363d;background:transparent;color:inherit;font:inherit;font-weight:600;cursor:pointer}
  button.primary{background:#1f6feb;border-color:#1f6feb;color:#fff} :focus-visible{outline:2px solid #79c0ff;outline-offset:2px}
</style></head><body><main><h1>${esc(title)}</h1>${body}</main></body></html>`);
}

/** Proves the form was shown to this person for exactly this request. */
function seal(accountId, request) {
  return createHmac('sha256', process.env.SCOPE_JWT_SECRET)
    .update(JSON.stringify(['oauth-consent', accountId, request.client_id, request.redirect_uri, request.scope, request.state ?? '', request.code_challenge]))
    .digest('hex');
}

const same = (a, b) => typeof a === 'string' && a.length === b.length && timingSafeEqual(Buffer.from(a), Buffer.from(b));

function redirectBack(req, res, request, params) {
  const url = new URL(request.redirect_uri);
  for (const [key, value] of Object.entries({ ...params, state: request.state, iss: publicOrigin(req) })) {
    if (value !== undefined) url.searchParams.set(key, value);
  }
  res.set('Cache-Control', 'no-store').redirect(303, url.href);
}

export function oauthRouter({ pool, fetchClient }) {
  const r = express.Router();
  const findClient = createClientDirectory({ pool, fetchImpl: fetchClient });
  const registrations = new SlidingWindowLimiter({ windowMs: 60_000, max: 20 });
  const lookups = new SlidingWindowLimiter({ windowMs: 60_000, max: 60 });
  const address = (req) => one(req.headers['fly-client-ip']) ?? req.ip ?? 'unknown';
  const limited = (limiter) => (req, res, next) => {
    const result = limiter.check(address(req), { now: Date.now() });
    if (result.allowed) return next();
    res.set('Retry-After', String(Math.ceil(result.retryAfterMs / 1000)))
      .status(429).json({ error: 'temporarily_unavailable', error_description: 'Too many requests.' });
  };
  const form = express.urlencoded({ extended: false, limit: '32kb' });
  const wrap = (handler) => (req, res) => handler(req, res).catch((error) => serverError(res, error));

  /* ------------------------------ discovery ------------------------------ */

  r.get(['/.well-known/oauth-protected-resource', '/.well-known/oauth-protected-resource/mcp'], (req, res) => res.json({
    resource: resourceUrl(req),
    resource_name: 'Scope',
    authorization_servers: [publicOrigin(req)],
    bearer_methods_supported: ['header'],
    // `admin` is left out so that clients do not ask for it unless a tool needs it.
    scopes_supported: DEFAULT_SCOPE.split(' '),
  }));

  r.get('/.well-known/oauth-authorization-server', (req, res) => {
    const origin = publicOrigin(req);
    res.json({
      issuer: origin,
      authorization_endpoint: `${origin}/oauth/authorize`,
      token_endpoint: `${origin}/oauth/token`,
      registration_endpoint: `${origin}/oauth/register`,
      revocation_endpoint: `${origin}/oauth/revoke`,
      scopes_supported: SCOPES,
      response_types_supported: ['code'],
      response_modes_supported: ['query'],
      grant_types_supported: ['authorization_code', 'refresh_token'],
      token_endpoint_auth_methods_supported: ['none'],
      revocation_endpoint_auth_methods_supported: ['none'],
      code_challenge_methods_supported: ['S256'],
      client_id_metadata_document_supported: true,
      // Every approval reply includes `iss`, but authorization_response_iss_parameter_supported
      // is not advertised: Codex 0.146 then insists on `iss` and fails to read it.
    });
  });

  r.post('/oauth/register', limited(registrations), wrap(async (req, res) => {
    const { redirect_uris: uris, client_name: name, token_endpoint_auth_method: method } = req.body ?? {};
    const reject = (error, description) => res.status(400).json({ error, error_description: description });
    if (!Array.isArray(uris) || !uris.length || uris.length > 10 || !uris.every(isAllowedRedirect)) {
      return reject('invalid_redirect_uri', 'redirect_uris must list 1 to 10 https addresses, or http addresses on localhost.');
    }
    if (method !== undefined && method !== 'none') {
      return reject('invalid_client_metadata', 'Only public clients are supported: token_endpoint_auth_method must be "none".');
    }
    const client_name = cleanName(name) || 'Unnamed app';
    const client_id = await registerClient(pool, { name: client_name, redirectUris: uris });
    res.status(201).set('Cache-Control', 'no-store').json({
      client_id, client_name, redirect_uris: uris, token_endpoint_auth_method: 'none',
      client_id_issued_at: Math.floor(Date.now() / 1000),
      grant_types: ['authorization_code', 'refresh_token'], response_types: ['code'],
    });
  }));

  /* ------------------------------- approval ------------------------------ */

  /**
   * Check a request to connect. Until the app and its return address are known to
   * be genuine, problems are shown here and never sent to that address.
   */
  async function readRequest(req, res, source) {
    const request = Object.fromEntries(
      ['client_id', 'redirect_uri', 'response_type', 'code_challenge', 'code_challenge_method', 'scope', 'state', 'resource']
        .map((key) => [key, one(source?.[key])]));
    const stop = (message) => page(res, 400, 'This app can’t connect', `<p>${esc(message)}</p><p>Go back to the app and try again.</p>`);
    let client;
    try {
      client = await findClient(request.client_id);
    } catch (error) {
      stop(`Scope could not check who is asking: ${error.message}.`);
      return null;
    }
    if (!client) { stop('Scope does not recognize the app. Its registration may have expired.'); return null; }
    if (!request.redirect_uri || !redirectMatches(client.redirectUris, request.redirect_uri)) {
      stop('The app asked to return to an address that it did not register.');
      return null;
    }
    const refuse = (error, error_description) => { redirectBack(req, res, request, { error, error_description }); return null; };
    if (request.response_type !== 'code') return refuse('unsupported_response_type', 'response_type must be code');
    if (request.code_challenge_method !== 'S256' || !/^[\w-]{43}$/.test(request.code_challenge ?? '')) {
      return refuse('invalid_request', 'PKCE with S256 is required');
    }
    if (request.resource && request.resource.replace(/\/$/, '') !== resourceUrl(req)) {
      return refuse('invalid_target', `resource must be ${resourceUrl(req)}`);
    }
    const wanted = new Set((request.scope ?? DEFAULT_SCOPE).split(' ').filter((name) => SCOPES.includes(name)));
    if (!wanted.size) return refuse('invalid_scope', `scope must be one or more of: ${SCOPES.join(' ')}`);
    // Each level includes the ones below it.
    const top = Math.max(...[...wanted].map((name) => SCOPES.indexOf(name)));
    request.scope = SCOPES.slice(0, top + 1).join(' ');
    return { client, request };
  }

  r.get('/oauth/authorize', limited(lookups), wrap(async (req, res) => {
    const found = await readRequest(req, res, req.query);
    if (!found) return;
    const { client, request } = found;
    const accountId = sessionAccount(req);
    if (!accountId) {
      // Browsers drop cookies over 4 KB, which would lose the request.
      if (encodeURIComponent(req.originalUrl).length > 3500) {
        return page(res, 400, 'This app can’t connect', '<p>The request is too long. Sign in to Scope first, then try again.</p>');
      }
      return redirectToLogin(res, req.originalUrl);
    }
    const boards = await listProjectBoards(pool, accountId);
    const back = new URL(request.redirect_uri);
    const local = back.protocol === 'http:';
    // The browser applies form-action to the redirect that follows, too.
    res.set('Content-Security-Policy', `default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'self' ${back.origin}`);
    const hidden = { ...request, seal: seal(accountId, request) };
    const scopes = request.scope.split(' ');
    page(res, 200, `Connect ${client.name} to Scope?`, `
      <p>${client.host ? `Identified by <strong>${esc(client.host)}</strong>. ` : 'This app chose its own name, and Scope has not checked it. '}After you approve, you return to <strong>${esc(back.host)}</strong>.</p>
      ${local ? '<p class="warn">This connects an app on your computer. Approve only if you just started this yourself.</p>' : ''}
      <p>It will be able to:</p><ul>${scopes.map((name) => `<li>${esc(MEANING[name])}</li>`).join('')}</ul>
      <form method="post" action="/oauth/authorize">
        ${Object.entries(hidden).filter(([, value]) => value !== undefined).map(([key, value]) => `<input type="hidden" name="${key}" value="${esc(value)}">`).join('')}
        ${scopes.includes('admin') ? '' : `<label for="board">Boards it can use</label>
        <select id="board" name="board"><option value="">All my boards</option>${boards.map((board) => `<option value="${esc(board.id)}">Only ${esc(board.name)} (${esc(board.key)})</option>`).join('')}</select>`}
        <div class="row"><button name="decision" value="deny">Cancel</button><button class="primary" name="decision" value="approve">Approve</button></div>
      </form>`);
  }));

  r.post('/oauth/authorize', form, wrap(async (req, res) => {
    const found = await readRequest(req, res, req.body);
    if (!found) return;
    const { client, request } = found;
    const accountId = sessionAccount(req);
    if (!accountId || !same(req.body.seal, seal(accountId, request))) {
      return page(res, 400, 'This request expired', '<p>Go back to the app and connect again.</p>');
    }
    if (req.body.decision !== 'approve') return redirectBack(req, res, request, { error: 'access_denied' });
    const tenantId = one(req.body.board) ?? null;
    if (tenantId && !(await listProjectBoards(pool, accountId)).some((board) => board.id === tenantId)) {
      return page(res, 400, 'This request expired', '<p>You no longer have access to that board. Go back to the app and connect again.</p>');
    }
    const code = await createGrant(pool, {
      accountId, client, scope: request.scope, tenantId, redirectUri: request.redirect_uri, codeChallenge: request.code_challenge,
    });
    redirectBack(req, res, request, { code });
  }));

  /* -------------------------------- tokens ------------------------------- */

  r.post('/oauth/token', form, wrap(async (req, res) => {
    res.set('Cache-Control', 'no-store');
    const body = req.body ?? {};
    const reject = (error, description) => res.status(400).json({ error, error_description: description });
    const clientId = one(body.client_id);
    if (!clientId) return reject('invalid_request', 'client_id is required');
    if (one(body.resource) && body.resource.replace(/\/$/, '') !== resourceUrl(req)) return reject('invalid_target', `resource must be ${resourceUrl(req)}`);
    let tokens;
    if (body.grant_type === 'authorization_code') {
      const verifier = one(body.code_verifier);
      if (!one(body.code) || !verifier) return reject('invalid_request', 'code and code_verifier are required');
      const challenge = createHash('sha256').update(verifier).digest('base64url');
      tokens = await redeem(pool, {
        token: body.code, kind: 'code', clientId,
        check: (code) => code.redirectUri === body.redirect_uri && code.codeChallenge === challenge,
      });
    } else if (body.grant_type === 'refresh_token') {
      if (!one(body.refresh_token)) return reject('invalid_request', 'refresh_token is required');
      tokens = await redeem(pool, { token: body.refresh_token, kind: 'refresh', clientId });
    } else {
      return reject('unsupported_grant_type', 'grant_type must be authorization_code or refresh_token');
    }
    if (!tokens) return reject('invalid_grant', 'The code or token is not valid, has expired, or was revoked.');
    res.json(tokens);
  }));

  // Always succeeds, so it cannot be used to test whether a token exists.
  r.post('/oauth/revoke', form, wrap(async (req, res) => {
    const { token, client_id: clientId } = req.body ?? {};
    if (one(token) && one(clientId)) await revokeByToken(pool, token, clientId);
    res.status(200).end();
  }));

  return r;
}
