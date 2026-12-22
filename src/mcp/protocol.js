/**
 * The MCP message layer, shared by the local stdio server and the hosted HTTP
 * endpoint (SCP-356). It serves both kinds of client:
 *
 *   - 2026-07-28: no handshake. Every request names its version in `_meta`,
 *     and `server/discover` describes the server.
 *   - 2025-11-25 and earlier: `initialize` first, then plain requests.
 *
 * Nothing is remembered between messages, so any hub process can answer any
 * request.
 *
 * A server is { info, instructions, tools(ctx), call(ctx, name, args), resources?, readResource? }.
 * `call` returns { data, text?, meta? } or throws. Errors thrown by a tool become
 * a tool result with `isError`, which the model can read and act on. A thrown
 * RpcError becomes a JSON-RPC error.
 */
import { normalizeError } from '../protocol.js';

export const MODERN_VERSION = '2026-07-28';
export const LEGACY_VERSIONS = Object.freeze(['2025-11-25', '2025-06-18', '2025-03-26', '2024-11-05']);
export const SUPPORTED_VERSIONS = Object.freeze([MODERN_VERSION, ...LEGACY_VERSIONS]);

const META = 'io.modelcontextprotocol/';
const LIST_TTL_MS = 300_000;

export class RpcError extends Error {
  constructor(code, message, { data, status = 200, headers } = {}) {
    super(message);
    this.code = code;
    this.data = data;
    this.status = status;
    this.headers = headers;
  }
}

/** Lists are wrapped, because older clients only accept an object here. */
export function structured(data, scope) {
  const body = data !== null && typeof data === 'object' && !Array.isArray(data)
    ? data : Array.isArray(data) ? { items: data } : { value: data ?? null };
  return scope ? { ...body, _scope: scope } : body;
}

function toolResult({ data, scope, text, meta }) {
  const structuredContent = structured(data, scope);
  return {
    content: [...(text ? [{ type: 'text', text }] : []), { type: 'text', text: JSON.stringify(structuredContent) }],
    structuredContent,
    ...(meta ? { _meta: meta } : {}),
  };
}

function toolError(error) {
  const { code, message, retryable, details } = normalizeError(error);
  const body = { error: { code, message, retryable, ...(details == null ? {} : { details }) } };
  return { content: [{ type: 'text', text: JSON.stringify(body) }], structuredContent: body, isError: true };
}

export function errorMessage(id, error) {
  const known = error instanceof RpcError;
  return {
    jsonrpc: '2.0',
    ...(id === undefined ? {} : { id }),
    error: {
      code: known ? error.code : -32603,
      message: known ? error.message : 'Internal error',
      ...(known && error.data !== undefined ? { data: error.data } : {}),
    },
  };
}

/** Undo the header encoding for names that are not plain ASCII. */
function headerValue(value) {
  const encoded = /^=\?base64\?(.*)\?=$/.exec(value);
  return encoded ? Buffer.from(encoded[1], 'base64').toString('utf8') : value;
}

/** HTTP only: the routing headers must agree with the body they describe. */
function checkHeaders(message, version, headers) {
  const mismatch = (name) => {
    throw new RpcError(-32020, `Header mismatch: ${name} is missing or does not match the request body`, { status: 400 });
  };
  if (headers['mcp-protocol-version'] !== version) mismatch('MCP-Protocol-Version');
  if (headers['mcp-method'] !== message.method) mismatch('Mcp-Method');
  const name = { 'tools/call': message.params.name, 'resources/read': message.params.uri }[message.method];
  if (name !== undefined && (typeof headers['mcp-name'] !== 'string' || headerValue(headers['mcp-name']) !== name)) mismatch('Mcp-Name');
}

async function dispatch(server, ctx, message, modern) {
  const params = message.params ?? {};
  const capabilities = { tools: {}, ...(server.resources ? { resources: {} } : {}) };
  const cache = modern ? { ttlMs: LIST_TTL_MS, cacheScope: 'public' } : {};
  switch (message.method) {
    case 'server/discover':
      if (!modern) break;
      return { supportedVersions: SUPPORTED_VERSIONS, capabilities, instructions: server.instructions, ...cache };
    case 'initialize':
      if (modern) break;
      return {
        protocolVersion: LEGACY_VERSIONS.includes(params.protocolVersion) ? params.protocolVersion : LEGACY_VERSIONS[0],
        capabilities, serverInfo: server.info, instructions: server.instructions,
      };
    case 'ping':
      if (modern) break;
      return {};
    case 'tools/list':
      return { tools: server.tools(ctx), ...cache };
    case 'tools/call': {
      const args = params.arguments ?? {};
      if (typeof params.name !== 'string' || !server.tools(ctx).some((tool) => tool.name === params.name)) {
        throw new RpcError(-32602, `Unknown tool: ${params.name}`);
      }
      try {
        return toolResult(await server.call(ctx, params.name, args));
      } catch (error) {
        if (error instanceof RpcError) throw error;
        return toolError(error);
      }
    }
    case 'resources/list':
      if (server.resources) return { resources: server.resources, ...cache };
      break;
    case 'resources/templates/list':
      if (server.resources) return { resourceTemplates: [], ...cache };
      break;
    case 'resources/read': {
      if (!server.resources) break;
      const contents = server.readResource(params.uri);
      if (!contents) throw new RpcError(-32602, `Unknown resource: ${params.uri}`);
      return { contents: [contents], ...cache };
    }
    default:
  }
  throw new RpcError(-32601, `Method not found: ${message.method}`, { status: modern ? 404 : 200 });
}

/**
 * Answer one parsed message. Returns { status, headers?, body }, where body is
 * null when the message needs no reply. Pass `headers` for HTTP requests.
 */
export async function handleMessage(server, ctx, message, { headers } = {}) {
  const valid = message && typeof message === 'object' && !Array.isArray(message);
  if (!valid || message.jsonrpc !== '2.0' || typeof message.method !== 'string') {
    // A reply to a request we never sent needs no answer.
    if (valid && message.id !== undefined && ('result' in message || 'error' in message)) return { status: 202, body: null };
    return { status: 400, body: errorMessage(null, new RpcError(-32600, 'Invalid request')) };
  }
  if (message.id === undefined) return { status: 202, body: null };
  const validId = typeof message.id === 'string' || typeof message.id === 'number';
  const params = message.params;
  if (!validId || (params !== undefined && (params === null || typeof params !== 'object' || Array.isArray(params)))) {
    return { status: 400, body: errorMessage(validId ? message.id : null, new RpcError(-32600, 'Invalid request')) };
  }
  try {
    const named = params?._meta?.[`${META}protocolVersion`];
    const header = headers?.['mcp-protocol-version'];
    const requested = named ?? header;
    const modern = named !== undefined || header === MODERN_VERSION;
    if (requested !== undefined && !(modern ? requested === MODERN_VERSION : LEGACY_VERSIONS.includes(requested))) {
      throw new RpcError(-32022, 'Unsupported protocol version', {
        status: 400, data: { supported: SUPPORTED_VERSIONS, requested },
      });
    }
    if (modern) {
      if (headers) checkHeaders({ ...message, params: params ?? {} }, named, headers);
      if (typeof params?._meta?.[`${META}clientCapabilities`] !== 'object') {
        throw new RpcError(-32602, `params._meta["${META}clientCapabilities"] is required`, { status: 400 });
      }
    }
    const result = await dispatch(server, ctx, message, modern);
    if (modern) {
      result.resultType = 'complete';
      result._meta = { ...result._meta, [`${META}serverInfo`]: server.info };
    }
    return { status: 200, body: { jsonrpc: '2.0', id: message.id, result } };
  } catch (error) {
    if (!(error instanceof RpcError)) process.stderr.write(`[mcp] ${error.stack || error}\n`);
    return { status: error.status ?? 200, headers: error.headers, body: errorMessage(message.id, error) };
  }
}
