/**
 * Runs board operations on an online board, for the CLI and the local MCP server.
 * Both talk to the hub's own /mcp endpoint, so an online board behaves the same
 * whichever way it is reached.
 */
import { randomUUID } from 'node:crypto';
import { hostname } from 'node:os';
import { ScopeCliError } from '../protocol.js';
import { readCredential } from '../remote-config.js';
import { LEGACY_VERSIONS } from './protocol.js';

const REPLY_TIMEOUT_MS = 60_000;

/**
 * Call one hub tool. Returns { data, scope }, with lists unwrapped again.
 * Writes to a board always carry a request id, so a reply lost on the network can
 * be retried without applying the change twice. Account changes, such as creating
 * a board, have no request id: pass `once` and a lost reply is reported instead.
 */
export async function callHubTool({ url, token = readCredential(url) }, name, args = {}, { write = false, once = false } = {}) {
  const base = String(url).replace(/\/+$/, '');
  if (!token) {
    throw new ScopeCliError(`Not signed in to ${base}. Run: scope auth login --remote ${base}`, { code: 'UNAUTHORIZED' });
  }
  const input = write && !args.requestId ? { ...args, requestId: `${hostname()}:${randomUUID()}` } : args;
  const send = () => fetch(`${base}/mcp`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json, text/event-stream',
      'MCP-Protocol-Version': LEGACY_VERSIONS[0],
      Authorization: `Bearer ${token}`,
    },
    body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name, arguments: input } }),
    signal: AbortSignal.timeout(REPLY_TIMEOUT_MS),
  });
  let res;
  try {
    res = await (once ? send() : send().catch(send));
  } catch (error) {
    throw new ScopeCliError(
      `Could not reach the online board at ${base}: ${error.cause?.message ?? error.message}. ${once ? 'Check whether it was done before trying again.' : 'Nothing was changed on this computer.'}`,
      { code: 'HUB_UNREACHABLE', retryable: !once, details: write ? { requestId: input.requestId } : null },
    );
  }
  const reply = await res.json().catch(() => null);
  if (res.status === 401) {
    throw new ScopeCliError(`Your sign-in to ${base} is no longer valid. Run: scope auth login --remote ${base}`, { code: 'UNAUTHORIZED' });
  }
  if (res.status === 429) {
    throw new ScopeCliError('The online board is receiving too many requests. Try again shortly.', { code: 'RATE_LIMITED', retryable: true });
  }
  if (!reply?.result) {
    const hint = res.status === 404 ? ' This hub may be too old for online boards.' : '';
    throw new ScopeCliError(`${base} answered HTTP ${res.status}: ${reply?.error?.message ?? 'unexpected reply'}.${hint}`, { code: 'HUB_ERROR' });
  }
  const { structuredContent, isError } = reply.result;
  if (isError) {
    const { message, ...rest } = structuredContent.error;
    throw new ScopeCliError(message, rest);
  }
  const { _scope: scope, ...body } = structuredContent;
  return { data: scope?.list ? body.items : body, scope };
}
