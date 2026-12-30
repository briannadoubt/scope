/**
 * How the CLI's commands line up with MCP tools (SCP-356).
 *
 * Board commands map to src/operations.js. Commands that manage a hosted account
 * map to src/mcp/account-tools.js. The rest act on the user's own computer, so
 * they are available through the local MCP server's `scope_cli` tool and have no
 * meaning on the hosted one. test/operations-parity.test.js checks that every
 * CLI command and option lands in one of these places.
 */

/** Commands that only make sense on the user's computer, and why. */
export const MACHINE_COMMANDS = Object.freeze({
  mcp: 'is this server',
  init: 'creates .scope/ in a folder',
  doctor: 'checks and repairs files on this computer',
  'bridge bind': 'connects a Claude or Codex session on this computer',
  'bridge lifecycle': 'called by session hooks on this computer',
  'bridge unbind': 'connects a Claude or Codex session on this computer',
  'bridge list': 'lists sessions on this computer',
  'bridge status': 'lists sessions on this computer',
  'bridge hooks install': 'changes session hooks on this computer',
  'bridge hooks status': 'reads session hooks on this computer',
  'bridge run': 'runs a background process on this computer',
  sync: 'copies events between this computer and a hub',
  connect: 'links this folder to a hosted board',
  'move online': 'moves this folder\'s board to a hub',
  'move local': 'moves this folder\'s board to this computer',
  'events status': 'reads where this computer stores events',
  'events pack': 'packs an offline local board',
  'events unpack': 'restores individual event files on this computer',
  'events prune-local': 'verifies and recovers local storage on this computer',
  'events extract-local': 'extracts a local event snapshot into a new directory',
  'events move-to-local': 'moves event files on this computer',
  'events move-to-git': 'moves event files on this computer',
  'remote set': 'edits .scope/remote.json',
  'remote show': 'reads .scope/remote.json',
  'workspace add': 'registers a folder with the hub on this computer',
  'workspace list': 'lists folders registered with the hub on this computer',
  'workspace remove': 'unregisters a folder from the hub on this computer',
  'skills install': 'writes skill files on this computer',
  'skills path': 'reads skill files on this computer',
  'skills list': 'reads skill files on this computer',
  'ca fingerprint': 'certificate on this computer',
  'ca trust': 'certificate on this computer',
  'ca untrust': 'certificate on this computer',
  'ca path': 'certificate on this computer',
  'auth begin': 'stores a sign-in on this computer',
  'auth poll': 'stores a sign-in on this computer',
  'auth login': 'stores a sign-in on this computer',
  'auth status': 'reads the sign-in on this computer',
  'auth logout': 'removes the sign-in on this computer',
  pair: 'pairs a phone with the hub on this computer',
  'devices list': 'phones paired with the hub on this computer',
  'devices revoke': 'phones paired with the hub on this computer',
  'devices revoked': 'phones paired with the hub on this computer',
  'devices unrevoke': 'phones paired with the hub on this computer',
  'devices rename': 'phones paired with the hub on this computer',
  mailbox: 'runs a mailbox service on this computer',
  serve: 'runs the hub on this computer',
  preview: 'runs a preview server on this computer',
});

/** Commands that keep running; `scope_cli` starts these in the background. */
export const LONG_RUNNING_COMMANDS = Object.freeze(['serve', 'mailbox', 'preview', 'bridge run', 'pair']);

/** Commands `scope_cli` turns down, with what to do instead. */
export const REFUSED_COMMANDS = Object.freeze({
  mcp: 'The MCP server is already running.',
  'auth begin': 'Use scope_auth_begin, which keeps the sign-in secret out of the conversation.',
  'auth poll': 'Use scope_auth_poll.',
  'auth login': 'Use scope_auth_begin, then scope_auth_poll.',
});

/** Old `project` commands, kept for v1 scripts, and what replaced them. */
export const DEPRECATED_COMMANDS = Object.freeze({
  'project create': 'workspace_set', 'project list': 'workspace_show', 'project show': 'workspace_show',
  'project edit': 'workspace_set', 'project delete': null,
});

/** Walk a commander program into [{ path, args, options }]. */
export function cliSurface(program, prefix = []) {
  const found = [];
  for (const command of program.commands) {
    const path = [...prefix, command.name()];
    if (command.commands.length) found.push(...cliSurface(command, path));
    else {
      found.push({
        path: path.join(' '),
        args: command.registeredArguments.map((arg) => ({ name: arg.name(), required: arg.required })),
        options: command.options.map((option) => ({ flag: option.long, key: option.attributeName() })),
      });
    }
  }
  return found;
}

/** The operation property a CLI option sets, or null when it is skipped. */
export function optionProperty(operation, { flag, key }) {
  if (flag in operation.skip) return null;
  return operation.files[flag] ?? operation.options[flag] ?? key;
}
