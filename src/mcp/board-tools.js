/**
 * Board operations as MCP tools, for both the local and the hosted server.
 */
import { OPERATIONS, compactResult, getOperation, inputSchema, runOperation } from '../operations.js';
import { findAppliedRequest, successEnvelope, writeReceipt } from '../protocol.js';

const PREFIX = 'scope_';
const FULL = {
  type: 'boolean',
  description: 'Return every field of each ticket. By default lists are shortened.',
};

const title = (name) => name[0].toUpperCase() + name.slice(1).replaceAll('_', ' ');

export function describeTool(definition, extra = {}, required = []) {
  const schema = inputSchema(definition, extra);
  const needed = [...new Set([...(schema.required ?? []), ...required])];
  return {
    name: `${PREFIX}${definition.name}`,
    title: title(definition.name),
    description: definition.description,
    inputSchema: { ...schema, ...(needed.length ? { required: needed } : {}) },
    annotations: {
      readOnlyHint: !definition.write,
      destructiveHint: !!definition.destructive,
      openWorldHint: false,
    },
  };
}

/** Every board operation as a tool. `boardProps(operation)` adds the board selector. */
export function boardTools(boardProps) {
  return OPERATIONS.map((operation) => {
    const { props, required = [] } = boardProps(operation);
    return describeTool(operation, { ...(operation.compact ? { full: FULL } : {}), ...props }, required);
  });
}

export function boardOperation(toolName) {
  return toolName.startsWith(PREFIX) ? getOperation(toolName.slice(PREFIX.length)) : undefined;
}

/**
 * Run one operation, answering a repeated request id with the first result.
 * Returns the complete result; `commit()` stores the receipt, and callers run it
 * only once the change is saved.
 */
export function callOperation(operation, ctx, input) {
  const command = operation.cli ?? operation.name;
  const requestId = operation.write ? input.requestId : undefined;
  const earlier = findAppliedRequest(ctx.scopeDir, requestId, command);
  if (earlier) return { data: earlier.data, replayed: true, commit() {} };
  const data = runOperation(operation.name, ctx, input);
  return {
    data,
    replayed: false,
    commit(meta) {
      if (requestId) writeReceipt(ctx.scopeDir, requestId, command, successEnvelope(data, { command, requestId, replayed: false, ...meta }));
    },
  };
}

export const presentResult = (operation, data, full) => (full ? data : compactResult(operation, data));
