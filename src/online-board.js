/**
 * Running board commands on an online board (SCP-360).
 *
 * When a folder's .scope/remote.json says `"mode": "online"`, the board lives on
 * the hub and nowhere else. The CLI and the local MCP server send each board
 * command there. Nothing is copied to this computer, so when the hub cannot be
 * reached the command fails, and says so.
 */
import { existsSync, readFileSync } from 'node:fs';
import { basename, resolve } from 'node:path';
import { gitChangedFiles, gitExecutionContext } from './git-context.js';
import { callHubTool } from './mcp/hub-client.js';
import { optionProperty } from './mcp/cli-surface.js';
import { OPERATIONS } from './operations.js';
import { ScopeCliError } from './protocol.js';

const invalid = (message) => { throw new ScopeCliError(message, { code: 'INVALID_ARGUMENT' }); };
const csv = (raw) => String(raw).split(',').map((item) => item.trim()).filter(Boolean);

/** Run one operation on an online board. Returns { data, scope }. */
export function callOnlineOperation(board, operation, input, { cwd = process.cwd(), full = true } = {}) {
  const args = { ...input, board: board.project };
  // The hub cannot see this checkout, so describe it the way a local board would.
  if (operation.name === 'claim') {
    const git = gitExecutionContext(cwd);
    for (const [key, value] of [['worktree', git.worktree], ['branch', git.branch], ['base', git.baseSha]]) {
      if (args[key] === undefined && value) args[key] = value;
    }
  }
  if (operation.name === 'lease_renew' && !args.files) args.files = gitChangedFiles(cwd);
  if (operation.compact) args.full = full;
  return callHubTool(board, `scope_${operation.name}`, args, { write: operation.write });
}

export function operationForCommand(path) {
  return OPERATIONS.find((op) => op.cli === path || op.alsoCli?.includes(path)) ?? null;
}

/* ------------------------------- CLI input -------------------------------- */

function readFileOption(flag, path) {
  try { return readFileSync(path, 'utf8'); }
  catch (error) { return invalid(`Could not read ${flag}: ${error.message}`); }
}

/** Turn the text typed in a terminal into the type a property expects. */
function convert(name, schema, value) {
  if (typeof value !== 'string' || schema.type === 'string') return value;
  if (schema.type === 'integer') return Number(value);
  if (schema.type === 'array' && schema.items?.type === 'string' && !value.trim().startsWith('[')) return csv(value);
  if (name === 'ids') return csv(value);
  try { return JSON.parse(value); }
  catch (error) { return invalid(`${name} must be valid JSON: ${error.message}`); }
}

/**
 * Build an operation's input from a parsed commander command.
 * `readStdin` supplies piped input, and `edit(property)` opens an editor.
 */
export async function inputFromCommand(operation, command, { readStdin, edit }) {
  const input = {};
  const set = (name, value) => { input[name] = convert(name, operation.props[name], value); };
  command.registeredArguments.forEach((_argument, index) => {
    const name = operation.args[index];
    let value = command.processedArgs[index];
    if (!name || value === undefined) return;
    if (Array.isArray(value)) {
      if (!value.length) return;
      value = value.join(' ');
    }
    if (operation.fileArg === name) {
      const path = resolve(value);
      if (!existsSync(path)) invalid(`HTML file not found: ${path}`);
      input.name ??= basename(path);
      value = readFileOption(name, path);
    }
    set(name, value);
  });
  const files = [];
  for (const option of command.options) {
    const value = command.opts()[option.attributeName()];
    const name = optionProperty(operation, { flag: option.long, key: option.attributeName() });
    if (!name || value === undefined || value === false) continue;
    // A file wins over the same text given inline, as it does on a local board.
    if (option.long in operation.files) files.push([name, readFileOption(option.long, value)]);
    else set(name, value);
  }
  for (const [name, value] of files) set(name, value);
  if (operation.name === 'batch' && input.ops === undefined) {
    const raw = await readStdin();
    if (!raw.trim()) invalid('No ops given. Pass --file <path> or pipe a JSON array on stdin.');
    set('ops', raw);
  }
  if (command.opts().edit) {
    const name = operation.name === 'workspace_set' ? 'overview' : 'description';
    if (input[name] === undefined) input[name] = await edit(name, input);
  }
  return input;
}
