/**
 * The hosted MCP endpoint, /mcp (SCP-356). Online boards only.
 *
 * It accepts an API key or a token from an approved app. It never accepts the
 * website's cookie, so another site cannot use a signed-in browser to reach it.
 */
import express from 'express';
import { authenticateApiKey } from '../auth_hosted/apikeys.js';
import { publicOrigin } from '../auth_hosted/cloud-auth.js';
import { ROLE_RANK } from '../auth_hosted/schema.js';
import { SCOPES, authenticateAppToken, isAppToken } from '../auth_hosted/oauth-store.js';
import { resourceMetadataUrl } from '../auth_hosted/oauth.js';
import { listProjectBoards } from '../auth_hosted/tenant-board.js';
import { ensureReplica, mutateReplica, refreshReplica } from '../auth_hosted/tenant-replica.js';
import { validateInput } from '../operations.js';
import { ScopeCliError, workspaceRevision } from '../protocol.js';
import { checkEventQuota, recordEvents } from '../quota/quota.js';
import { rateLimitMiddleware } from '../quota/ratelimit.js';
import { ACCOUNT_TOOLS } from './account-tools.js';
import { boardOperation, boardTools, callOperation, describeTool, presentResult } from './board-tools.js';
import { handleMessage, RpcError } from './protocol.js';

const boardProp = (write) => ({
  type: 'string',
  description: `Board id or key, from scope_boards.${write ? '' : ' Optional if you have only one board.'}`,
});

const TOOLS = [
  ...ACCOUNT_TOOLS.map((tool) => describeTool(tool, tool.board ? { board: boardProp(tool.write) } : {}, tool.board && tool.write ? ['board'] : [])),
  ...boardTools((operation) => ({ props: { board: boardProp(operation.write) }, required: operation.write ? ['board'] : [] })),
];
const accountTool = (name) => ACCOUNT_TOOLS.find((tool) => `scope_${tool.name}` === name);

const fail = (message, code, extra) => { throw new ScopeCliError(message, { code, ...extra }); };

/** Find the named board among those the caller may use. Every call checks this again. */
async function resolveBoard({ pool, accountId, restrictedTo }, wanted, { write }) {
  const boards = (await listProjectBoards(pool, accountId)).filter((board) => !restrictedTo || board.id === restrictedTo);
  const choices = boards.map(({ id, key, name }) => ({ id, key, name }));
  if (!wanted) {
    if (write) fail('Name the board to change, using `board`.', 'BOARD_REQUIRED', { details: { boards: choices } });
    if (boards.length === 1) return boards[0];
    fail(boards.length ? 'You have more than one board. Name one, using `board`.' : 'You have no online boards. Create one with scope_board_create.', 'BOARD_REQUIRED', { details: { boards: choices } });
  }
  const byId = boards.find((board) => board.id === wanted);
  const matches = byId ? [byId] : boards.filter((board) => board.key.toLowerCase() === String(wanted).toLowerCase());
  if (matches.length > 1) fail(`More than one board has the key ${wanted}. Use its id.`, 'BOARD_AMBIGUOUS', { details: { boards: choices } });
  if (!matches.length) fail(`No board "${wanted}" that you can use.`, 'NOT_FOUND', { details: { boards: choices } });
  return matches[0];
}

function requireAccess(ctx, needed, minRole, board) {
  if (!ctx.scopes.includes(needed)) {
    const scope = SCOPES.slice(0, SCOPES.indexOf(needed) + 1).join(' ');
    throw new RpcError(-32003, `This connection does not have ${needed} access.`, {
      status: 403,
      headers: { 'WWW-Authenticate': `Bearer error="insufficient_scope", scope="${scope}", resource_metadata="${ctx.metadataUrl}", error_description="${needed} access is needed"` },
    });
  }
  if (board && ROLE_RANK[board.role] < ROLE_RANK[minRole]) fail(`Your role on ${board.name} is ${board.role}, which cannot do this.`, 'FORBIDDEN_ROLE');
}

export function hostedMcpRouter({ pool, version, onSaved }) {
  const server = {
    info: { name: 'scope', title: 'Scope', version },
    instructions: 'Scope online boards. Call scope_boards to see which boards you can use, and pass its id or key as `board`. Anything that changes a board must name it. Claim a ticket before working on it and complete it when done. Results include _scope, which says which board was used.',
    tools: () => TOOLS,
    async call(ctx, name, args) {
      const tool = accountTool(name);
      const operation = tool ?? boardOperation(name);
      const { board: wanted, full, ...input } = args;
      if (wanted !== undefined && typeof wanted !== 'string') fail('board must be a string', 'INVALID_ARGUMENT');
      const onBoard = !tool || tool.board;
      if (!onBoard && wanted !== undefined) fail('unknown argument: board', 'INVALID_ARGUMENT');
      const needed = tool ? tool.access : operation.write ? 'write' : 'read';
      requireAccess(ctx, needed);
      validateInput(operation, input);
      const board = onBoard ? await resolveBoard(ctx, wanted, operation) : null;
      if (board) requireAccess(ctx, needed, tool?.board ?? (operation.write ? 'member' : 'viewer'), board);
      const scope = board ? { board: board.key, id: board.id, name: board.name, kind: 'online' } : { kind: 'account' };
      const result = tool
        ? { data: await tool.run({ ...ctx, tenantId: board?.id, role: board?.role }, input) }
        : await runOnBoard(ctx, board, operation, input);
      const data = tool ? result.data : presentResult(operation, result.data, full);
      return {
        data,
        scope: {
          ...scope,
          ...(result.revision ? { revision: result.revision } : {}),
          ...(result.replayed ? { replayed: true } : {}),
          ...(Array.isArray(data) ? { list: true } : {}),
        },
      };
    },
  };

  async function runOnBoard(ctx, board, operation, { by, ...input }) {
    const rep = await ensureReplica(pool, board.id);
    // History always names the signed-in person. What the caller calls itself is
    // recorded as the agent acting for them, so it cannot pose as someone else.
    const run = () => {
      const call = callOperation(operation, {
        db: rep.db, scopeDir: rep.scopeDir, actor: ctx.accountId, model: by ?? null, cliVersion: version,
      }, input);
      return { ...call, revision: workspaceRevision(rep.scopeDir) };
    };
    if (!operation.write) {
      await refreshReplica(pool, rep);
      return run();
    }
    const quota = await checkEventQuota(pool, board.id, 1);
    if (!quota.allowed) fail(`This board has used its ${quota.limit} changes for today.`, 'QUOTA_EVENTS', { details: { used: quota.used, limit: quota.limit } });
    const { value, saved, cursor } = await mutateReplica(pool, rep, run);
    value.commit({ revision: value.revision });
    if (saved) {
      recordEvents(pool, board.id, saved).catch(() => {});
      onSaved(board.id, cursor);
    }
    return value;
  }

  const r = express.Router();
  r.use('/mcp', (req, res, next) => {
    res.set('Cache-Control', 'no-store');
    const { origin } = req.headers;
    if (origin && origin !== publicOrigin(req)) return res.status(403).json({ error: 'origin not allowed' });
    next();
  });
  r.use('/mcp', async (req, res, next) => {
    try {
      const [, token] = /^Bearer (.+)$/i.exec(req.headers.authorization ?? '') ?? [];
      const key = token ?? req.headers['x-api-key'];
      let caller = null;
      if (typeof key === 'string' && key.startsWith('sk_')) {
        const found = await authenticateApiKey(pool, key);
        if (found) caller = { accountId: found.accountId, scopes: SCOPES, restrictedTo: null };
      } else if (token && isAppToken(token)) {
        caller = await authenticateAppToken(pool, token);
      }
      const metadataUrl = resourceMetadataUrl(req);
      if (!caller) {
        res.set('WWW-Authenticate', `Bearer ${key ? 'error="invalid_token", ' : ''}resource_metadata="${metadataUrl}", scope="read write"`);
        return res.status(401).json({ error: 'unauthorized' });
      }
      req.mcp = { pool, metadataUrl, ...caller };
      next();
    } catch (error) { next(error); }
  });
  r.use('/mcp', rateLimitMiddleware({
    getPrincipal: (req) => req.mcp.accountId, getTenant: (req) => `acct:${req.mcp.accountId}`,
  }));
  r.post('/mcp', async (req, res) => {
    const { status, headers, body } = await handleMessage(server, req.mcp, req.body, { headers: req.headers });
    if (headers) res.set(headers);
    if (body) res.status(status).json(body); else res.status(status).end();
  });
  // No server-to-client stream and no sessions, so there is nothing to GET or DELETE.
  r.all('/mcp', (_req, res) => res.set('Allow', 'POST').status(405).json({ error: 'use POST' }));
  return r;
}
