/**
 * The local MCP server, run by `scope mcp` (SCP-356). It works on the board of
 * the folder the agent is in. If that folder uses an online board, each call goes
 * to the hub instead.
 */
import { randomUUID } from 'node:crypto';
import { spawn } from 'node:child_process';
import { mkdirSync, openSync, readFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';

import { findScopeDir } from '../db.js';
import { gitChangedFiles, gitExecutionContext } from '../git-context.js';
import { ScopeCliError, workspaceRevision } from '../protocol.js';
import { onlineBoard } from '../remote-config.js';
import { getWorkspace } from '../repo.js';
import { bindRegisteredAgent } from '../session-bridge.js';
import { openWorkspaceDb } from '../workspace-open.js';
import { ACCOUNT_TOOLS } from './account-tools.js';
import { boardOperation, boardTools, callOperation, presentResult } from './board-tools.js';
import { DEPRECATED_COMMANDS, LONG_RUNNING_COMMANDS, MACHINE_COMMANDS, REFUSED_COMMANDS } from './cli-surface.js';
import { callHubTool } from './hub-client.js';
import { errorMessage, handleMessage, RpcError } from './protocol.js';

const SCOPE_BIN = fileURLToPath(new URL('../../bin/scope.js', import.meta.url));
const WIDGET_URI = 'ui://scope/board.html';
const COMMAND_TIMEOUT_MS = 120_000;
const COMMANDS = [
  ...Object.keys(MACHINE_COMMANDS), ...Object.keys(DEPRECATED_COMMANDS), ...ACCOUNT_TOOLS.map((tool) => tool.cli),
];

const workspacePath = {
  type: 'string',
  description: 'Folder of the project to use. Defaults to the project this session is in.',
};
const text = (description) => ({ type: 'string', description });

/* --------------------------------- folders -------------------------------- */

function folder(path) {
  const env = process.env;
  return resolve(path || env.SCOPE_WORKSPACE || env.CLAUDE_PROJECT_DIR || env.CODEX_WORKSPACE_ROOT || env.INIT_CWD || process.cwd());
}

function scopeDirFor(path) {
  const cwd = folder(path);
  const scopeDir = findScopeDir(cwd, { useEnv: !path });
  if (!scopeDir) {
    throw new ScopeCliError(`No Scope board in ${cwd}. To create one, call scope_cli with args ["init"].`, { code: 'WORKSPACE_NOT_FOUND' });
  }
  return { cwd, scopeDir };
}

/** Run a board operation on whichever board the folder uses. */
async function runOperationTool(server, operation, args) {
  const { workspacePath: path, full, ...input } = args;
  const { cwd, scopeDir } = scopeDirFor(path);
  const online = onlineBoard(scopeDir);
  if (online) {
    if (operation.write && operation.props.worktree && !input.worktree) Object.assign(input, claimDefaults(cwd, input));
    if (operation.name === 'lease_renew' && !input.files) input.files = gitChangedFiles(cwd);
    return callHubTool(online, `scope_${operation.name}`,
      { ...input, board: online.project, ...(operation.compact ? { full: !!full } : {}) }, { write: operation.write });
  }
  const { db } = openWorkspaceDb(scopeDir);
  try {
    const ctx = {
      db, scopeDir, actor: null, model: process.env.SCOPE_MODEL || null, cliVersion: server.info.version,
      git: () => gitExecutionContext(cwd),
      changedFiles: () => gitChangedFiles(cwd),
      onAgentRegistered: (_agent, { agent, provider }) => bindRegisteredAgent({ scopeDir, agentId: agent, provider }),
    };
    const { data, replayed, commit } = callOperation(operation, ctx, input);
    const revision = workspaceRevision(scopeDir);
    commit({ revision });
    const { key, name } = getWorkspace(db);
    return {
      data: presentResult(operation, data, full),
      scope: { board: key, name, kind: 'local', revision, ...(replayed ? { replayed } : {}) },
    };
  } finally {
    db.close();
  }
}

function claimDefaults(cwd, input) {
  const git = gitExecutionContext(cwd);
  return Object.fromEntries(Object.entries({ worktree: git.worktree, branch: input.branch ?? git.branch, base: input.base ?? git.baseSha })
    .filter(([, value]) => value));
}

/* ---------------------------------- CLI ----------------------------------- */

function runCli(args, cwd) {
  return new Promise((done, fail) => {
    const child = spawn(process.execPath, [SCOPE_BIN, '--json', ...args], {
      cwd, stdio: ['ignore', 'pipe', 'pipe'], timeout: COMMAND_TIMEOUT_MS,
    });
    let stdout = '';
    let stderr = '';
    child.stdout.on('data', (chunk) => { stdout += chunk; });
    child.stderr.on('data', (chunk) => { stderr += chunk; });
    child.once('error', fail);
    child.once('close', (code, signal) => {
      let envelope;
      try { envelope = JSON.parse(stdout.trim() || stderr.trim()); } catch { /* plain text output */ }
      if (envelope?.ok === false) {
        const { message, ...rest } = envelope.error;
        return fail(new ScopeCliError(message, rest));
      }
      if (code !== 0) {
        return fail(new ScopeCliError(signal ? `The command was stopped after ${COMMAND_TIMEOUT_MS / 1000} seconds.` : (stderr || stdout).trim() || `Exit code ${code}`, { code: 'COMMAND_FAILED' }));
      }
      done(envelope?.ok ? envelope.data : { output: (stdout + stderr).trim() });
    });
  });
}

/** Start a command that keeps running, and report what it printed first. */
async function startCli(args, cwd) {
  const dir = join(homedir(), '.scope', 'logs');
  mkdirSync(dir, { recursive: true });
  const log = join(dir, `${args.filter((arg) => /^[a-z]+$/.test(arg)).join('-')}-${Date.now()}.log`);
  const output = openSync(log, 'a', 0o600);
  const child = spawn(process.execPath, [SCOPE_BIN, ...args], { cwd, detached: true, stdio: ['ignore', output, output] });
  child.unref();
  const exit = await new Promise((done) => {
    child.once('error', () => done(-1));
    child.once('exit', done);
    setTimeout(() => done(undefined), 2500);
  });
  const printed = readFileSync(log, 'utf8').trim();
  if (exit) throw new ScopeCliError(printed || `Exit code ${exit}`, { code: 'COMMAND_FAILED' });
  return { running: exit === undefined, pid: child.pid, log, output: printed };
}

async function runCliTool({ args, workspacePath: path }) {
  if (!Array.isArray(args) || !args.length || !args.every((arg) => typeof arg === 'string')) {
    throw new ScopeCliError('args must be a list of strings, for example ["doctor"]', { code: 'INVALID_ARGUMENT' });
  }
  const command = [args.slice(0, 3), args.slice(0, 2), args.slice(0, 1)].map((words) => words.join(' ')).find((name) => COMMANDS.includes(name));
  if (!command) {
    throw new ScopeCliError(`scope_cli does not run "${args.join(' ')}". Board commands have their own tools, such as scope_ticket_create. scope_cli runs: ${COMMANDS.filter((name) => !(name in REFUSED_COMMANDS)).join(', ')}`, { code: 'INVALID_ARGUMENT' });
  }
  if (command in REFUSED_COMMANDS) throw new ScopeCliError(REFUSED_COMMANDS[command], { code: 'INVALID_ARGUMENT' });
  const help = args.includes('--help') || args.includes('-h');
  return { data: await (LONG_RUNNING_COMMANDS.includes(command) && !help ? startCli : runCli)(args, folder(path)) };
}

/* ------------------------------ sign-in, board view ----------------------- */

function extraTools(server) {
  const signIns = new Map();
  const remote = text('Hub address. Defaults to the one this project uses.');
  const withRemote = (command, args) => [...command, ...(args.remote ? ['--remote', args.remote] : [])];
  const view = (mode) => async (args) => {
    const { data, scope } = await runOperationTool(server, boardOperation('scope_workspace_show'), args);
    return { data: boardView(data, mode), scope, meta: { 'ui.resourceUri': WIDGET_URI } };
  };
  const widget = { ui: { resourceUri: WIDGET_URI } };
  return [
    {
      name: 'scope_cli', write: true, destructive: true, openWorld: true, required: ['args'],
      description: `Run a Scope command that manages this computer or your hosted account rather than one board, such as init, doctor, connect, serve or projects list. Add "--help" to see a command's options. Commands: ${COMMANDS.filter((name) => !(name in REFUSED_COMMANDS)).join(', ')}.`,
      props: { args: { type: 'array', items: { type: 'string' }, description: 'Command words and options, for example ["workspace", "list"].' }, workspacePath },
      run: runCliTool,
    },
    {
      name: 'scope_auth_status', description: 'Check whether this computer is signed in to a hub.', props: { remote, workspacePath }, openWorld: true,
      run: async (args) => ({ data: await runCli(withRemote(['auth', 'status'], args), folder(args.workspacePath)) }),
    },
    {
      name: 'scope_auth_begin', write: true, openWorld: true, required: ['remote'],
      description: 'Start signing this computer in to a hub. Give the user the returned link and code to approve in their browser, then call scope_auth_poll.',
      props: { remote: text('Hub address, for example https://scope-hub.fly.dev.'), name: text('Label for this computer.'), workspacePath },
      async run(args) {
        const { device_code: deviceCode, ...grant } = await runCli([...withRemote(['auth', 'begin'], args), ...(args.name ? ['--name', args.name] : [])], folder(args.workspacePath));
        const flowId = randomUUID();
        signIns.set(flowId, { deviceCode, remote: grant.remote });
        return { data: { flowId, ...grant } };
      },
    },
    {
      name: 'scope_auth_poll', write: true, openWorld: true, required: ['flowId'],
      description: 'Finish a sign-in after the user approves it.', props: { flowId: text('From scope_auth_begin.'), workspacePath },
      async run(args) {
        const flow = signIns.get(args.flowId);
        if (!flow) throw new ScopeCliError('Unknown or finished sign-in. Call scope_auth_begin again.', { code: 'NOT_FOUND' });
        const data = await runCli(['auth', 'poll', '--remote', flow.remote, '--device-code', flow.deviceCode], folder(args.workspacePath));
        if (data.authenticated) signIns.delete(args.flowId);
        return { data };
      },
    },
    {
      name: 'scope_auth_logout', write: true, destructive: true,
      description: 'Remove this computer\'s sign-in to a hub.', props: { remote, workspacePath },
      run: async (args) => ({ data: await runCli(withRemote(['auth', 'logout'], args), folder(args.workspacePath)) }),
    },
    { name: 'scope_render_board', description: 'Show the board to the user.', props: { workspacePath }, meta: widget, run: view('inline') },
    { name: 'scope_render_sidebar', description: 'Show the board to the user in a sidebar.', props: { workspacePath }, meta: widget, run: view('sidebar') },
  ];
}

/** The short board the widget draws. */
function boardView({ key, name, columns: statuses, tickets }, mode) {
  const having = (id) => tickets.filter((ticket) => ticket.status === id);
  const columns = statuses.map(({ id }) => ({ status: id, tickets: having(id).slice(0, mode === 'sidebar' ? 12 : 6) }));
  const open = statuses.filter((column) => !column.terminal && column.id !== 'done' && column.id !== 'cancelled');
  const counts = {
    open: open.reduce((total, { id }) => total + having(id).length, 0),
    inProgress: having('in_progress').length, review: having('in_review').length, done: having('done').length,
  };
  return {
    mode, columns, counts, workspace: { key, name },
    summary: `${counts.open} open, ${counts.inProgress} active, ${counts.review} in review`,
  };
}

/* --------------------------------- server --------------------------------- */

export function createLocalServer({ version }) {
  const server = {
    info: { name: 'scope', title: 'Scope', version },
    instructions: 'Scope is the kanban board for the project this session is in. Start with scope_board or scope_ready. Claim a ticket before working on it and complete it when done. Results include _scope, which says which board was used. Use scope_cli for setup and other commands that are not about one board.',
    resources: [{ uri: WIDGET_URI, name: 'scope-board', title: 'Scope board', mimeType: 'text/html;profile=mcp-app' }],
    readResource: (uri) => (uri === WIDGET_URI
      ? { uri, mimeType: 'text/html;profile=mcp-app', text: readFileSync(join(dirname(fileURLToPath(import.meta.url)), 'scope-widget.html'), 'utf8') }
      : null),
  };
  const extras = extraTools(server);
  const tools = [
    ...boardTools(() => ({ props: { workspacePath } })),
    ...extras.map(({ name, description, props, required = [], write, destructive, openWorld, meta }) => ({
      name, description,
      inputSchema: { type: 'object', properties: props, ...(required.length ? { required } : {}), additionalProperties: false },
      annotations: { readOnlyHint: !write, destructiveHint: !!destructive, openWorldHint: !!openWorld },
      ...(meta ? { _meta: meta } : {}),
    })),
  ];
  server.tools = () => tools;
  server.call = async (_ctx, name, args) => {
    const extra = extras.find((tool) => tool.name === name);
    if (!extra) return runOperationTool(server, boardOperation(name), args);
    const unknown = Object.keys(args).find((key) => !Object.hasOwn(extra.props, key));
    if (unknown) throw new ScopeCliError(`unknown argument: ${unknown}`, { code: 'INVALID_ARGUMENT' });
    for (const key of extra.required ?? []) if (!args[key]) throw new ScopeCliError(`${key} is required`, { code: 'INVALID_ARGUMENT' });
    return extra.run(args);
  };
  return server;
}

/** Serve over stdio: one JSON message per line. Returns when stdin closes. */
export async function runLocalMcp({ version }) {
  // Anything else on stdout would corrupt the stream.
  console.log = console.info = (...args) => console.error(...args);
  const server = createLocalServer({ version });
  const reply = (body) => process.stdout.write(`${JSON.stringify(body)}\n`);
  for await (const line of createInterface({ input: process.stdin, crlfDelay: Infinity })) {
    if (!line.trim()) continue;
    let message;
    try {
      message = JSON.parse(line);
    } catch {
      reply(errorMessage(null, new RpcError(-32700, 'Parse error')));
      continue;
    }
    // Not awaited: a slow command must not hold up other requests.
    handleMessage(server, {}, message).then(({ body }) => { if (body) reply(body); });
  }
}
