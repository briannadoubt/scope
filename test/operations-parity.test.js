import test from 'node:test';
import assert from 'node:assert/strict';

import { buildProgram } from '../src/cli.js';
import { OPERATIONS, compactResult, getOperation, inputSchema, runOperation } from '../src/operations.js';
import { ACCOUNT_TOOLS } from '../src/mcp/account-tools.js';
import { DEPRECATED_COMMANDS, MACHINE_COMMANDS, cliSurface, optionProperty } from '../src/mcp/cli-surface.js';
import { createTempScope } from './helpers.js';

/** The MCP must give just as much access as the CLI (SCP-356). */
const surface = cliSurface(buildProgram());
const operationFor = (path) => OPERATIONS.find((op) => op.cli === path || op.alsoCli?.includes(path));

test('every CLI command is reachable through MCP', () => {
  const unmapped = surface.map(({ path }) => path).filter((path) =>
    !operationFor(path) && !ACCOUNT_TOOLS.some((tool) => tool.cli === path)
    && !(path in MACHINE_COMMANDS) && !(path in DEPRECATED_COMMANDS));
  assert.deepEqual(unmapped, [], 'add these to src/operations.js, or explain them in src/mcp/cli-surface.js');
});

test('mappings name real CLI commands, once each', () => {
  const real = new Set(surface.map(({ path }) => path));
  const mapped = [
    ...OPERATIONS.flatMap((op) => [op.cli, ...(op.alsoCli ?? [])]), ...ACCOUNT_TOOLS.map((tool) => tool.cli),
    ...Object.keys(MACHINE_COMMANDS), ...Object.keys(DEPRECATED_COMMANDS),
  ].filter(Boolean);
  assert.deepEqual(mapped.filter((path) => !real.has(path)), []);
  assert.equal(new Set(mapped).size, mapped.length);
});

test('every argument and option of a board command has a matching property', () => {
  const problems = [];
  for (const command of surface) {
    const operation = OPERATIONS.find((op) => op.cli === command.path);
    if (!operation) continue;
    const wanted = command.args.filter((arg) => !(`[${arg.name}]` in operation.skip));
    if (wanted.length !== operation.args.length) problems.push(`${command.path}: expected ${wanted.length} arguments`);
    for (const name of operation.args) if (!operation.props[name]) problems.push(`${command.path}: argument ${name}`);
    for (const option of command.options) {
      const property = optionProperty(operation, option);
      if (property && !operation.props[property]) problems.push(`${command.path} ${option.flag}: no property ${property}`);
    }
  }
  assert.deepEqual(problems, []);
});

test('every operation runs its real code path and has a usable schema', () => {
  const names = OPERATIONS.map((op) => op.name);
  assert.equal(new Set(names).size, names.length);
  for (const op of OPERATIONS) {
    assert.ok(op.description, op.name);
    const schema = inputSchema(op);
    for (const name of op.required) assert.ok(schema.properties[name], `${op.name}.${name}`);
  }
});

test('operations: a full piece of work, retries, revision checks and bad input', () => {
  const scope = createTempScope();
  const ctx = { db: scope.db, scopeDir: scope.scopeDir, actor: 'bri', model: null, cliVersion: 'test' };
  const run = (name, input) => runOperation(name, ctx, input);
  try {
    const epic = run('ticket_create', { title: 'Epic', type: 'epic' });
    const story = run('ticket_create', { title: 'Story', parent: epic.id, labels: ['a'], status: 'todo' });
    const other = run('ticket_create', { title: 'Other', status: 'todo' });
    run('link_add', { from: other.id, type: 'blocked_by', to: story.id });
    assert.deepEqual(run('ready').map((item) => item.ticket.id), [story.id]);
    assert.equal(run('ready', { id: other.id }).readiness.state, 'blocked');
    run('contract_set', { id: story.id, acceptance: ['works'] });
    assert.deepEqual(run('contract_show', { id: story.id }).acceptance, ['works']);

    const claim = run('claim', { id: story.id, agent: 'claude' });
    run('lease_renew', { leaseId: claim.lease.leaseId, agent: 'claude' });
    run('discover', { id: story.id, type: 'fact', body: 'found' });
    run('plan_revise', { id: story.id, body: 'plan' });
    run('comment', { id: story.id, body: 'hello' });
    const page = run('artifact_add', { id: story.id, name: 'r.html', content: '<!doctype html><html><body>x</body></html>' });
    assert.match(run('artifact_show', { id: story.id, artifactId: page.id }).content, /x/);
    run('complete', { id: story.id, attemptId: claim.attempt.attemptId, agent: 'claude' });
    assert.equal(run('ticket_show', { id: story.id }).status, 'done');
    assert.equal(run('epic_list')[0].progress.done, 1);
    assert.equal(run('epic_children', { id: epic.id }).length, 1);
    assert.equal(run('ticket_search', { query: 'Other' })[0].id, other.id);
    assert.equal(run('history', { id: story.id })[0].changed_by !== undefined, true);

    run('agent_register', { agent: 'claude' });
    run('agent_register', { agent: 'codex' });
    const sent = run('message_send', { from: 'claude', to: 'codex', body: 'hi' });
    assert.equal(run('message_inbox', { agent: 'codex' })[0].messageId, sent.messageId);
    run('message_ack', { messageId: sent.messageId, agent: 'codex' });

    const events = run('events', { limit: 5 });
    assert.equal(run('events', { since: events[4].id, limit: 1 }).length, 1);
    for (const name of ['capabilities', 'board', 'workspace_show', 'metrics', 'agents', 'conflicts', 'activity', 'ticket_list']) run(name);
    const compact = compactResult(getOperation('ticket_list'), run('ticket_list'));
    assert.equal(compact[0].description, undefined);

    assert.throws(() => run('status', { ids: [other.id], status: 'done', ifRevision: 'sha256:old' }), { code: 'STALE_REVISION' });
    assert.throws(() => run('ticket_show', { id: 'NOPE-1' }), { code: 'NOT_FOUND' });
    assert.throws(() => run('ticket_show', {}), /id is required/);
    assert.throws(() => run('ticket_show', { id: other.id, constructor: 'x' }), /unknown argument/);
    assert.throws(() => run('ticket_edit', { ids: 'x' }), /list of strings/);
    assert.throws(() => run('ticket_delete', { id: epic.id }), /children/);
    assert.equal(run('ticket_edit', { ids: [other.id, epic.id], priority: 'high' }).updated.length, 2);
    assert.equal(run('workspace_rekey', { newKey: 'app' }).key, 'APP');
  } finally { scope.cleanup(); }
});
