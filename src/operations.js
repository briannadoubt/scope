/**
 * Board operations (SCP-356) — the one list of things an agent can do to a
 * board. The local MCP server, the hosted MCP endpoint, and the CLI (when a
 * repo points at an online board) all run these definitions, so the three
 * cannot drift apart. test/operations-parity.test.js walks the real CLI and
 * fails when a command or option has no mapping here.
 *
 * Each operation has:
 *   name     tool name without the `scope_` prefix
 *   cli      the CLI command it matches, or null when it has no direct match
 *   args     CLI positional arguments, in order, as property names
 *   options  CLI option -> property name, where it is not simply camelCase
 *   skip     CLI options with no property, each with the reason
 *   files    CLI options that read a file into a property
 *   write    true when it changes the board
 *   props    JSON Schema properties
 *   run      (ctx, input) => data, in exactly the shape the CLI prints as `data`
 *
 * ctx is { db, scopeDir, actor, model, git?, changedFiles?, onAgentRegistered?, cliVersion? }.
 * Operations are synchronous: the hosted hub relies on that to run one inside a
 * single serialized save.
 */
import {
  addComment, addRelation, applyBatch, createTicket, deleteTicket, epicProgress, getArtifact,
  getTicket, getWorkspace, listArtifacts, listComments, listEpicChildren, listHistory,
  listRelations, listTickets, listWorkspaceHistory, putArtifact, rekeyWorkspace, removeArtifact,
  removeRelation, searchTickets, setMutationContext, updateTicket, updateWorkspace,
} from './repo.js';
import {
  DISCOVERY_TYPES, activeLease, addDiscovery, agentMetrics, claimNext, claimTicket, completeWork,
  contextPack, createHandoff, enrichTicketsWithExecution, executionState, finishAttempt, getAttempt,
  getContract, getLatestHandoff, listConflicts, listReady, parallelPlan, readiness, releaseLease,
  renewLease, resolveConflict, revisePlan, setContract,
} from './agent-runtime.js';
import { acquireResources, phaseReadiness, releaseResources } from './agent-resources.js';
import {
  AGENT_PRESENCE_STATUSES, acknowledgeMessage, getAgent, getMessage, heartbeatAgent, listAgents,
  listConversation, listInbox, registerAgent, replyToMessage, sendMessage,
} from './agent-mailbox.js';
import { coordinatorView } from './coordinator-view.js';
import { buildCapabilities } from './capabilities.js';
import { eventsDir, readAllEvents } from './event-store.js';
import { PRIORITIES, RELATION_TYPES, TICKET_TYPES } from './enums.js';
import { ScopeCliError, workspaceRevision } from './protocol.js';

/* ------------------------------ schema helpers ---------------------------- */

const str = (description, extra = {}) => ({ type: 'string', ...(description ? { description } : {}), ...extra });
const bool = (description) => ({ type: 'boolean', description });
const int = (description, extra = {}) => ({ type: 'integer', description, ...extra });
const strings = (description) => ({ type: 'array', items: { type: 'string' }, description });
const list = (description) => ({ type: 'array', description });
const object = (description) => ({ type: 'object', description });

const ticketId = str('Ticket id, e.g. "SCP-12".');
const by = str('Who made the change, shown in history.');
const agentName = str('Stable agent identity, e.g. "claude:reviewer".');
const ttl = (fallback) => str(`Duration such as "20m" or "2h". Default ${fallback}.`);

const missing = (message) => { throw new ScopeCliError(message, { code: 'NOT_FOUND' }); };
const invalid = (message) => { throw new ScopeCliError(message, { code: 'INVALID_ARGUMENT' }); };
const orNull = (value) => (value === 'none' ? null : value);
const who = (ctx, input) => input.by ?? ctx.actor ?? undefined;

function requireTicket(db, id) {
  return getTicket(db, id) ?? missing(`Ticket not found: ${id}`);
}

function ticketFields(input) {
  const fields = {};
  if (input.title) fields.title = input.title;
  if (input.description !== undefined) fields.description = input.description;
  if (input.status) fields.status = input.status;
  if (input.priority) fields.priority = input.priority;
  if (input.parent !== undefined) fields.parent_id = orNull(input.parent);
  if (input.branch !== undefined) fields.branch = orNull(input.branch);
  if (input.pr !== undefined) fields.pr_url = orNull(input.pr);
  if (input.assignee !== undefined) fields.assignee = input.assignee;
  if (input.labels !== undefined) fields.labels = input.labels;
  return fields;
}

const DEPRECATED_PROJECT = { '--project': 'deprecated: only checks the board key' };
const EDITOR = { '--edit': 'opens a terminal editor; send the text instead' };

/* -------------------------------- operations ------------------------------ */

const defs = [
  /* board and workspace */
  {
    name: 'capabilities', cli: 'capabilities',
    description: 'Describe the Scope protocol, this board\'s statuses, and the batch operation formats.',
    run: (ctx) => buildCapabilities({ cliVersion: ctx.cliVersion, workspace: getWorkspace(ctx.db) }),
  },
  {
    name: 'board', cli: 'board', skip: DEPRECATED_PROJECT, compact: true,
    description: 'List every ticket on the board, with its status and who is working on it.',
    props: { epic: str('Only tickets in this epic.') },
    run: ({ db }, input) => enrichTicketsWithExecution(db, listTickets(db, { parentId: input.epic })),
  },
  {
    name: 'workspace_show', cli: 'workspace show', compact: ['tickets', 'epics'],
    description: 'Show the board\'s key, name, description, overview and tickets.',
    run: ({ db }) => {
      const tickets = listTickets(db);
      return { ...getWorkspace(db), tickets, epics: tickets.filter((ticket) => ticket.type === 'epic') };
    },
  },
  {
    name: 'workspace_set', cli: 'workspace set', write: true,
    skip: EDITOR, files: { '--overview-file': 'overview' },
    description: 'Change the board\'s name, description, overview, columns or key. To change the key of existing tickets too, use workspace_rekey.',
    props: {
      key: str('2-10 uppercase letters or digits.'), name: str(), description: str(), overview: str('Markdown.'),
      columns: list('Board columns, as returned by workspace_show.'), by,
    },
    run: (ctx, input) => {
      const fields = {};
      if (input.key) fields.key = input.key.toUpperCase();
      if (input.name) fields.name = input.name;
      for (const field of ['description', 'overview', 'columns']) {
        if (input[field] !== undefined) fields[field] = input[field];
      }
      return updateWorkspace(ctx.db, fields, who(ctx, input), ctx.model);
    },
  },
  {
    name: 'workspace_rekey', cli: 'workspace rekey', args: ['newKey'], write: true, destructive: true,
    description: 'Change the board key and renumber every ticket to match (MA-1 becomes APP-1). Only when a person asked for it.',
    props: { newKey: str('2-10 uppercase letters or digits.'), by }, required: ['newKey'],
    run: (ctx, input) => rekeyWorkspace(ctx.db, input.newKey.toUpperCase(), { actor: who(ctx, input), model: ctx.model }),
  },
  {
    name: 'activity', cli: null,
    description: 'List recent changes across the whole board.',
    props: { limit: int('Maximum entries.', { minimum: 1, maximum: 500 }) },
    run: ({ db }, input) => listWorkspaceHistory(db, { limit: input.limit ?? 50 }),
  },
  {
    name: 'events', cli: 'watch', skip: { '--once': 'always returns the current events and ends' },
    description: 'Read the board\'s recorded events after a given event id. Call again with the last id to follow along.',
    props: { since: str('Return events after this event id.'), limit: int('Maximum events. Default 200.', { minimum: 1, maximum: 1000 }) },
    run: ({ scopeDir }, input) => {
      const events = readAllEvents(eventsDir(scopeDir));
      const start = input.since ? events.findIndex((event) => event.id === input.since) + 1 : 0;
      if (input.since && start === 0) missing(`Event not found: ${input.since}`);
      return events.slice(start, start + (input.limit ?? 200));
    },
  },

  /* tickets */
  {
    name: 'ticket_create', cli: 'ticket create', args: ['title'], write: true,
    skip: { ...DEPRECATED_PROJECT, ...EDITOR }, files: { '--description-file': 'description' },
    description: 'Create an epic, story or bug.',
    props: {
      title: str('Short, human-readable title.'), type: str('Default story.', { enum: [...TICKET_TYPES] }),
      description: str('Markdown.'), status: str('Status id. Default backlog.'),
      priority: str('Default medium.', { enum: [...PRIORITIES] }), parent: str('Parent epic id.'),
      branch: str('Git branch.'), pr: str('Pull request URL.'), assignee: str(), labels: strings('Labels.'), by,
    },
    required: ['title'],
    run: (ctx, input) => createTicket(ctx.db, {
      type: input.type ?? 'story', title: input.title, description: input.description ?? '',
      status: input.status ?? 'backlog', priority: input.priority ?? 'medium', parent: input.parent,
      branch: input.branch, prUrl: input.pr, assignee: input.assignee, labels: input.labels ?? [],
      actor: who(ctx, input), model: ctx.model,
    }),
  },
  {
    name: 'ticket_list', cli: 'ticket list', skip: DEPRECATED_PROJECT, compact: true,
    description: 'List tickets, optionally filtered.',
    props: {
      type: str('', { enum: [...TICKET_TYPES] }), status: str('Status id.'),
      parent: str('Parent epic id, or "none" for top-level tickets.'), assignee: str(),
    },
    run: ({ db }, input) => listTickets(db, {
      type: input.type, status: input.status, assignee: input.assignee,
      ...(input.parent ? { parentId: orNull(input.parent) } : {}),
    }),
  },
  {
    name: 'ticket_search', cli: 'ticket search', args: ['query'], compact: true,
    description: 'Search tickets and comments by text.',
    props: { query: str('Words to look for.'), limit: int('Maximum results. Default 50.', { minimum: 1, maximum: 200 }) },
    required: ['query'],
    run: ({ db }, input) => searchTickets(db, input.query, { limit: input.limit ?? 50 }),
  },
  {
    name: 'ticket_show', cli: 'ticket show', args: ['id'],
    description: 'Show one ticket with its relations, comments, artifacts, children and current work.',
    props: { id: ticketId }, required: ['id'],
    run: ({ db }, input) => {
      const ticket = requireTicket(db, input.id);
      const epic = ticket.type === 'epic';
      return {
        ...ticket, relations: listRelations(db, ticket.id), comments: listComments(db, ticket.id),
        artifacts: listArtifacts(db, ticket.id), children: epic ? listEpicChildren(db, ticket.id) : [],
        progress: epic ? epicProgress(db, ticket.id) : undefined, execution: executionState(db, ticket.id),
      };
    },
  },
  {
    name: 'ticket_edit', cli: 'ticket edit', args: ['ids'], write: true,
    skip: EDITOR, files: { '--description-file': 'description' },
    description: 'Edit one ticket, or several at once with the same change. Several are changed together or not at all.',
    props: {
      ids: strings('Ticket ids.'), title: str(), description: str('Markdown.'), status: str('Status id.'),
      priority: str('', { enum: [...PRIORITIES] }), parent: str('Parent epic id, or "none" to clear.'),
      branch: str('Git branch, or "none" to clear.'), pr: str('Pull request URL, or "none" to clear.'),
      assignee: str(), labels: strings('Replaces the current labels.'), by,
    },
    required: ['ids'],
    run: (ctx, input) => {
      const fields = ticketFields(input);
      if (input.ids.length === 1) {
        const ticket = requireTicket(ctx.db, input.ids[0]);
        return updateTicket(ctx.db, ticket.id, fields, who(ctx, input), ctx.model);
      }
      applyBatch(ctx.db, input.ids.map((id) => ({ op: 'update', id, fields })), { actor: who(ctx, input), model: ctx.model });
      return { updated: input.ids };
    },
  },
  {
    name: 'ticket_delete', cli: 'ticket delete', args: ['id'], write: true, destructive: true,
    description: 'Permanently delete a ticket. Prefer setting its status to cancelled, which keeps its history.',
    props: { id: ticketId, yes: bool('Required to delete an epic that has children. They are detached, not deleted.'), by },
    required: ['id'],
    run: (ctx, input) => {
      const ticket = requireTicket(ctx.db, input.id);
      const children = ticket.type === 'epic' ? listEpicChildren(ctx.db, ticket.id).length : 0;
      if (children && !input.yes) {
        invalid(`Refusing to delete epic ${ticket.id} with ${children} children without yes (children will be detached, not deleted).`);
      }
      deleteTicket(ctx.db, ticket.id, who(ctx, input), ctx.model);
      return { deleted: ticket.id };
    },
  },
  {
    name: 'status', cli: 'status', args: ['ids', 'status'], write: true,
    description: 'Move one or more tickets to a status. Several are moved together or not at all.',
    props: { ids: strings('Ticket ids.'), status: str('Status id, e.g. "in_progress".'), by }, required: ['ids', 'status'],
    run: (ctx, input) => {
      if (input.ids.length === 1) return updateTicket(ctx.db, input.ids[0], { status: input.status }, who(ctx, input), ctx.model);
      applyBatch(ctx.db, input.ids.map((id) => ({ op: 'status', id, status: input.status })), { actor: who(ctx, input), model: ctx.model });
      return { updated: input.ids, status: input.status };
    },
  },
  {
    name: 'branch', cli: 'branch', args: ['id', 'branch'], write: true,
    description: 'Read or set a ticket\'s git branch. Leave out branch to read it.',
    props: { id: ticketId, branch: str('Branch name, or "none" to clear.'), inProgress: bool('Also move the ticket to in_progress.'), by },
    required: ['id'],
    run: (ctx, input) => {
      const ticket = requireTicket(ctx.db, input.id);
      if (input.branch === undefined) return { id: ticket.id, branch: ticket.branch };
      const fields = { branch: orNull(input.branch) };
      if (input.inProgress && fields.branch) fields.status = 'in_progress';
      return updateTicket(ctx.db, ticket.id, fields, who(ctx, input), ctx.model);
    },
  },
  {
    name: 'pr', cli: 'pr', args: ['id', 'url'], write: true,
    description: 'Read or set a ticket\'s pull request. Leave out url to read it.',
    props: {
      id: ticketId, url: str('Pull request URL, or "none" to clear.'),
      inReview: bool('Also move the ticket to in_review.'), merged: bool('Also move the ticket to done.'), by,
    },
    required: ['id'],
    run: (ctx, input) => {
      const ticket = requireTicket(ctx.db, input.id);
      if (input.url === undefined) return { id: ticket.id, pr_url: ticket.pr_url };
      const fields = { pr_url: orNull(input.url) };
      if (input.merged) fields.status = 'done';
      else if (input.inReview && fields.pr_url) fields.status = 'in_review';
      return updateTicket(ctx.db, ticket.id, fields, who(ctx, input), ctx.model);
    },
  },
  {
    name: 'comment', cli: 'comment', args: ['id', 'body'], write: true,
    description: 'Add a comment to a ticket.',
    props: { id: ticketId, body: str('Markdown.'), by }, required: ['id', 'body'],
    run: (ctx, input) => addComment(ctx.db, input.id, input.body, who(ctx, input), ctx.model),
  },
  {
    name: 'history', cli: 'history', args: ['id'],
    description: 'Show a ticket\'s change history.',
    props: { id: ticketId }, required: ['id'],
    run: ({ db }, input) => listHistory(db, requireTicket(db, input.id).id),
  },
  {
    name: 'epic_list', cli: 'epic list', skip: { '[projectKey]': 'deprecated: only checks the board key' }, compact: true,
    description: 'List epics with their progress.',
    run: ({ db }) => listTickets(db, { type: 'epic' }).map((epic) => ({ ...epic, progress: epicProgress(db, epic.id) })),
  },
  {
    name: 'epic_children', cli: 'epic children', args: ['id'], compact: true,
    description: 'List the tickets in an epic.',
    props: { id: str('Epic id.') }, required: ['id'],
    run: ({ db }, input) => {
      const epic = getTicket(db, input.id) ?? missing(`Epic not found: ${input.id}`);
      if (epic.type !== 'epic') invalid(`${epic.id} is not an epic (it's a ${epic.type}).`);
      return listEpicChildren(db, epic.id);
    },
  },
  {
    name: 'batch', cli: 'batch', files: { '--file': 'ops' }, write: true, destructive: true,
    description: 'Apply many changes together: all succeed or none do. Call capabilities for the operation formats. "$ref" refers to a ticket created earlier in the same batch.',
    props: { ops: { type: 'array', items: { type: 'object', properties: { op: { type: 'string' } }, required: ['op'] } }, by },
    required: ['ops'],
    run: (ctx, input) => applyBatch(ctx.db, input.ops, { actor: who(ctx, input), model: ctx.model }),
  },

  /* relations */
  {
    name: 'link_add', cli: 'link add', args: ['from', 'type', 'to'], write: true,
    description: 'Link two tickets. The reverse link is added automatically.',
    props: { from: ticketId, type: str('', { enum: [...RELATION_TYPES] }), to: ticketId, by }, required: ['from', 'type', 'to'],
    run: (ctx, input) => addRelation(ctx.db, input.from, input.to, input.type, who(ctx, input), ctx.model),
  },
  {
    name: 'link_remove', cli: 'link remove', args: ['from', 'type', 'to'], write: true, destructive: true,
    description: 'Remove a link between two tickets.',
    props: { from: ticketId, type: str('', { enum: [...RELATION_TYPES] }), to: ticketId, by }, required: ['from', 'type', 'to'],
    run: (ctx, input) => {
      removeRelation(ctx.db, input.from, input.to, input.type, who(ctx, input), ctx.model);
      return { ok: true };
    },
  },
  {
    name: 'link_list', cli: 'link list', args: ['id'],
    description: 'List a ticket\'s links.', props: { id: ticketId }, required: ['id'],
    run: ({ db }, input) => listRelations(db, input.id),
  },

  /* artifacts */
  {
    name: 'artifact_add', cli: 'artifact add', args: ['id', 'content'], fileArg: 'content', write: true,
    description: 'Attach a self-contained HTML page to a ticket, or replace the one with the same name.',
    props: { id: ticketId, name: str('File name, e.g. "report.html".'), content: str('The full HTML.'), by },
    required: ['id', 'name', 'content'],
    run: (ctx, input) => putArtifact(ctx.db, input.id, { name: input.name, content: input.content, mimeType: 'text/html' }, who(ctx, input), ctx.model),
  },
  {
    name: 'artifact_list', cli: 'artifact list', args: ['id'],
    description: 'List the HTML pages attached to a ticket.', props: { id: ticketId }, required: ['id'],
    run: ({ db }, input) => listArtifacts(db, requireTicket(db, input.id).id),
  },
  {
    name: 'artifact_show', cli: 'artifact show', args: ['id', 'artifactId'],
    description: 'Read an attached HTML page.', props: { id: ticketId, artifactId: str() }, required: ['id', 'artifactId'],
    run: ({ db }, input) => getArtifact(db, input.id, input.artifactId) ?? missing(`Artifact not found: ${input.artifactId}`),
  },
  {
    name: 'artifact_remove', cli: 'artifact remove', args: ['id', 'artifactId'], write: true, destructive: true,
    description: 'Remove an attached HTML page.', props: { id: ticketId, artifactId: str(), by }, required: ['id', 'artifactId'],
    run: (ctx, input) => {
      if (!removeArtifact(ctx.db, input.id, input.artifactId, who(ctx, input), ctx.model)) missing(`Artifact not found: ${input.artifactId}`);
      return { deleted: input.artifactId };
    },
  },

  /* finding and claiming work */
  {
    name: 'ready', cli: 'ready', args: ['id'],
    description: 'List work that is ready to claim, explain whether one ticket is ready, or plan safe parallel work.',
    props: {
      id: ticketId, capabilities: strings('What the agent can do.'), parent: str('Limit to one epic.'),
      plan: bool('Return groups that can safely run in parallel.'), compact: bool('Shorter plan records. Needs plan.'),
      budgetBytes: int('Size limit for a compact plan. Default 16384.', { minimum: 2048, maximum: 1048576 }),
      cursor: str('Continue a compact plan.'), since: str('Skip the reply if a compact plan has not changed.'),
    },
    run: ({ db }, input) => {
      const options = { capabilities: input.capabilities ?? [], parentId: input.parent };
      if (input.id && input.plan) invalid('plan cannot be combined with a specific ticket id');
      if ((input.compact || input.cursor || input.since) && !input.plan) invalid('compact options require plan');
      if ((input.cursor || input.since) && !input.compact) invalid('cursor and since require compact');
      if (input.plan) {
        return input.compact
          ? coordinatorView(db, { ...options, budgetBytes: input.budgetBytes ?? 16384, cursor: input.cursor, since: input.since })
          : parallelPlan(db, options);
      }
      if (input.id) return { ticket: requireTicket(db, input.id), readiness: readiness(db, input.id, { capabilities: options.capabilities }) };
      return listReady(db, options);
    },
  },
  {
    name: 'claim', cli: 'claim', args: ['id'], write: true,
    description: 'Claim a ticket, or the best ready one if id is left out. Only one agent can hold a ticket. Keep the returned leaseId and attemptId.',
    props: {
      id: ticketId, agent: agentName, ttl: ttl('20m'), capabilities: strings('What the agent can do.'),
      files: strings('Repository files it expects to change.'), worktree: str(), branch: str(), base: str('Base commit.'),
      parent: str('When claiming the next ticket, limit to one epic.'),
    },
    required: ['agent'],
    run: (ctx, input) => {
      const git = ctx.git?.() ?? {};
      const options = {
        agent: input.agent, ttl: input.ttl ?? '20m', capabilities: input.capabilities ?? [], files: input.files ?? [],
        worktree: input.worktree ?? git.worktree, branch: input.branch ?? git.branch, baseSha: input.base ?? git.baseSha,
        parentId: input.parent, model: ctx.model,
      };
      return input.id ? claimTicket(ctx.db, input.id, options) : claimNext(ctx.db, options);
    },
  },
  {
    name: 'resource_ready', cli: 'resource ready', args: ['id'],
    description: 'Check whether the resources for a phase of a ticket are free.',
    props: { id: ticketId, phase: str() }, required: ['id', 'phase'],
    run: ({ db }, input) => phaseReadiness(db, input.id, input.phase),
  },
  {
    name: 'resource_acquire', cli: 'resource acquire', args: ['leaseId'], write: true,
    description: 'Reserve the resources for a phase under an existing lease.',
    props: { leaseId: str(), agent: agentName, phase: str() }, required: ['leaseId', 'agent', 'phase'],
    run: (ctx, input) => acquireResources(ctx.db, input.leaseId, { agent: input.agent, phase: input.phase, model: ctx.model }),
  },
  {
    name: 'resource_release', cli: 'resource release', args: ['leaseId'], write: true,
    description: 'Release resources reserved for a phase.',
    props: { leaseId: str(), agent: agentName, phase: str() }, required: ['leaseId', 'agent', 'phase'],
    run: (ctx, input) => releaseResources(ctx.db, input.leaseId, { agent: input.agent, phase: input.phase, model: ctx.model }),
  },
  {
    name: 'lease_show', cli: 'lease show', args: ['id'],
    description: 'Show who currently holds a ticket.', props: { id: ticketId }, required: ['id'],
    run: ({ db }, input) => activeLease(db, input.id),
  },
  {
    name: 'lease_renew', cli: 'lease renew', args: ['leaseId'], write: true,
    description: 'Extend a claim during long work.',
    props: { leaseId: str(), agent: agentName, ttl: ttl('20m'), files: strings('Files changed or expected to change.') },
    required: ['leaseId', 'agent'],
    run: (ctx, input) => {
      const git = ctx.git?.() ?? {};
      return renewLease(ctx.db, input.leaseId, {
        agent: input.agent, ttl: input.ttl ?? '20m', files: input.files ?? ctx.changedFiles?.() ?? [],
        worktree: git.worktree, branch: git.branch, baseSha: git.baseSha, model: ctx.model,
      });
    },
  },
  {
    name: 'lease_release', cli: 'lease release', args: ['leaseId'], write: true,
    description: 'Give up a claim without finishing the work.',
    props: { leaseId: str(), agent: agentName, reason: str() }, required: ['leaseId', 'agent'],
    run: (ctx, input) => releaseLease(ctx.db, input.leaseId, { agent: input.agent, reason: input.reason ?? 'released', model: ctx.model }),
  },
  {
    name: 'contract_show', cli: 'contract show', args: ['id'],
    description: 'Show a ticket\'s acceptance criteria, required checks and policies.', props: { id: ticketId }, required: ['id'],
    run: ({ db }, input) => getContract(db, input.id),
  },
  {
    name: 'contract_set', cli: 'contract set', args: ['id'], options: { '--verify': 'verify' }, write: true,
    description: 'Set a ticket\'s acceptance criteria, required checks and policies. Fields left out keep their value.',
    props: {
      id: ticketId, acceptance: list('Acceptance criteria.'), constraints: list('Constraints.'), verify: list('Verification commands.'),
      capabilities: strings('Required capabilities.'), policy: object('Policy settings.'), by,
    },
    required: ['id'],
    run: (ctx, input) => {
      const current = getContract(ctx.db, input.id) ?? {};
      return setContract(ctx.db, input.id, {
        acceptance: input.acceptance ?? current.acceptance ?? [], constraints: input.constraints ?? current.constraints ?? [],
        verificationCommands: input.verify ?? current.verificationCommands ?? [],
        requiredCapabilities: input.capabilities ?? current.requiredCapabilities ?? [], policy: input.policy ?? current.policy ?? {},
      }, who(ctx, input), ctx.model);
    },
  },
  {
    name: 'attempt_show', cli: 'attempt show', args: ['attemptId'],
    description: 'Show one attempt at a ticket.', props: { attemptId: str() }, required: ['attemptId'],
    run: ({ db }, input) => getAttempt(db, input.attemptId) ?? missing(`Attempt not found: ${input.attemptId}`),
  },
  {
    name: 'attempt_finish', cli: 'attempt finish', args: ['attemptId'], write: true,
    description: 'End an attempt. To finish the ticket as well, use complete.',
    props: {
      attemptId: str(), outcome: str('', { enum: ['succeeded', 'failed', 'handed_off', 'cancelled'] }), agent: agentName,
      summary: str(), failure: str(), evidence: list('Evidence.'), verification: list('Checks run: {command, ok}.'),
    },
    required: ['attemptId', 'outcome', 'agent'],
    run: (ctx, input) => finishAttempt(ctx.db, input.attemptId, {
      outcome: input.outcome, agent: input.agent, summary: input.summary, failure: input.failure,
      evidence: input.evidence ?? [], verification: input.verification ?? [], model: ctx.model,
    }),
  },
  {
    name: 'complete', cli: 'complete', args: ['id'], options: { '--attempt': 'attemptId' }, write: true,
    description: 'Finish claimed work: record evidence, release the claim and move the ticket to done.',
    props: {
      id: ticketId, attemptId: str('From claim.'), agent: agentName, summary: str(), evidence: list('Evidence.'),
      verification: list('Checks run: {command, ok}.'), branch: str(), pr: str('Pull request URL.'),
    },
    required: ['id', 'attemptId', 'agent'],
    run: (ctx, input) => completeWork(ctx.db, input.id, {
      attemptId: input.attemptId, agent: input.agent, summary: input.summary, evidence: input.evidence ?? [],
      verification: input.verification ?? [], branch: input.branch, prUrl: input.pr, model: ctx.model,
    }),
  },
  {
    name: 'discover', cli: 'discover', args: ['id', 'type', 'body'], write: true,
    description: 'Record something learned while working: a decision, fact, risk, blocker or question.',
    props: { id: ticketId, type: str('', { enum: [...DISCOVERY_TYPES] }), body: str(), data: object('Structured details.'), by },
    required: ['id', 'type', 'body'],
    run: (ctx, input) => addDiscovery(ctx.db, input.id, { type: input.type, body: input.body, data: input.data ?? {}, author: who(ctx, input), model: ctx.model }),
  },
  {
    name: 'handoff', cli: 'handoff create', args: ['id'], options: { '--attempt': 'attemptId' }, write: true,
    description: 'Hand unfinished work to another agent, with what was decided and what is left.',
    props: {
      id: ticketId, agent: agentName, summary: str(), to: str('Receiving agent or role.'), attemptId: str('Default: the latest attempt.'),
      decisions: list('Default: recorded decisions.'), remaining: list('Work left.'), blockers: list('Default: recorded blockers.'),
      verification: list('Default: from the attempt.'), evidence: list('Default: from the attempt.'), files: strings('Changed files.'),
      keepAttempt: bool('Record the handoff but keep the claim.'),
    },
    required: ['id', 'agent', 'summary'],
    run: (ctx, input) => createHandoff(ctx.db, input.id, {
      agent: input.agent, summary: input.summary, toAgent: input.to, attemptId: input.attemptId, decisions: input.decisions,
      remaining: input.remaining, blockers: input.blockers, verification: input.verification, evidence: input.evidence,
      files: input.files, finishAttempt: input.keepAttempt ? false : undefined, model: ctx.model,
    }),
  },
  {
    name: 'handoff_show', cli: 'handoff show', args: ['id'],
    description: 'Show the latest handoff for a ticket.', props: { id: ticketId }, required: ['id'],
    run: ({ db }, input) => getLatestHandoff(db, input.id),
  },
  {
    name: 'plan_revise', cli: 'plan revise', args: ['id', 'body'], write: true,
    description: 'Record a new version of a ticket\'s plan, keeping earlier versions.',
    props: { id: ticketId, body: str(), reason: str(), by }, required: ['id', 'body'],
    run: (ctx, input) => revisePlan(ctx.db, input.id, { body: input.body, reason: input.reason, actor: who(ctx, input), model: ctx.model }),
  },
  {
    name: 'context', cli: 'context', args: ['id'],
    description: 'Get a compact briefing for working on a ticket.',
    props: {
      id: ticketId, since: str('Only changes after this cursor or time.'), cursor: str('Continue a long briefing.'),
      detail: str('Fetch one referenced record.'), budget: int('Size limit in tokens. Default 4000.', { minimum: 256, maximum: 262144 }),
    },
    required: ['id'],
    run: ({ db }, input) => contextPack(db, input.id, { since: input.since, cursor: input.cursor, detail: input.detail, budget: input.budget ?? 4000 }),
  },
  {
    name: 'metrics', cli: 'metrics', description: 'Report claim health, failures and contention.',
    run: ({ db }) => agentMetrics(db),
  },
  {
    name: 'conflicts', cli: 'conflicts list', args: ['id'],
    description: 'List edits that conflict because two agents changed the same thing at once.',
    props: { id: ticketId, all: bool('Include resolved ones.') },
    run: ({ db }, input) => listConflicts(db, { ticketId: input.id, unresolvedOnly: !input.all }),
  },
  {
    name: 'conflict_resolve', cli: 'conflicts resolve', args: ['conflictId'], write: true,
    description: 'Settle a conflict by choosing the final value.',
    props: { conflictId: str(), value: { description: 'The value to keep.' }, by }, required: ['conflictId', 'value'],
    run: (ctx, input) => resolveConflict(ctx.db, input.conflictId, { value: input.value, actor: who(ctx, input), model: ctx.model }),
  },

  /* agents and messages */
  {
    name: 'agent_register', cli: 'agent register', args: ['agent'], write: true,
    description: 'Register an agent so others can find and message it.',
    props: {
      agent: agentName, displayName: str(), provider: str('e.g. "anthropic" or "openai".'), capabilities: strings('What it can do.'),
      metadata: object('Extra details.'), status: str('Default online.', { enum: [...AGENT_PRESENCE_STATUSES] }), ttl: ttl('2m'), by,
    },
    required: ['agent'],
    run: (ctx, input) => {
      const result = registerAgent(ctx.db, input.agent, {
        displayName: input.displayName, provider: input.provider, capabilities: input.capabilities ?? [], metadata: input.metadata ?? {},
        status: input.status ?? 'online', ttl: input.ttl ?? '2m', actor: who(ctx, input), model: ctx.model,
      });
      const sessionBridge = ctx.onAgentRegistered?.(result, input);
      return sessionBridge ? { ...result, sessionBridge } : result;
    },
  },
  {
    name: 'agent_heartbeat', cli: 'agent heartbeat', args: ['agent'], write: true,
    description: 'Tell others an agent is still active.',
    props: {
      agent: agentName, status: str('', { enum: [...AGENT_PRESENCE_STATUSES] }), capabilities: strings('What it can do.'),
      metadata: object('Extra details.'), ttl: ttl('2m'), by,
    },
    required: ['agent'],
    run: (ctx, input) => heartbeatAgent(ctx.db, input.agent, {
      status: input.status, capabilities: input.capabilities, metadata: input.metadata, ttl: input.ttl ?? '2m',
      actor: who(ctx, input), model: ctx.model,
    }),
  },
  {
    name: 'agents', cli: 'agent list', options: { '--online': 'onlineOnly' },
    description: 'List registered agents.', props: { onlineOnly: bool('Leave out offline agents.') },
    run: ({ db }, input) => listAgents(db, { includeOffline: !input.onlineOnly }),
  },
  {
    name: 'agent_show', cli: 'agent show', args: ['agent'],
    description: 'Show one agent.', props: { agent: agentName }, required: ['agent'],
    run: ({ db }, input) => getAgent(db, input.agent) ?? missing(`Agent not found: ${input.agent}`),
  },
  {
    name: 'message_send', cli: 'message send', options: { '--artifacts': 'artifactRefs' }, write: true,
    description: 'Send a message to another agent. Never include passwords or keys: messages are stored on the board.',
    props: {
      from: agentName, to: agentName, body: str(), kind: str('e.g. "question" or "review_request". Default question.'), ticket: ticketId,
      thread: str(), replyTo: str('Message id.'), correlation: str(), artifactRefs: list('References to attached work.'), ttl: str('When it expires.'), by,
    },
    required: ['from', 'to', 'body'],
    run: (ctx, input) => sendMessage(ctx.db, {
      fromAgent: input.from, toAgent: input.to, body: input.body, kind: input.kind ?? 'question', ticketId: input.ticket, threadId: input.thread,
      replyTo: input.replyTo, correlationId: input.correlation, artifactRefs: input.artifactRefs ?? [], ttl: input.ttl,
      actor: who(ctx, input), model: ctx.model,
    }),
  },
  {
    name: 'message_reply', cli: 'message reply', args: ['messageId'], options: { '--artifacts': 'artifactRefs' }, write: true,
    description: 'Reply to a message.',
    props: { messageId: str(), from: agentName, body: str(), kind: str('Default reply.'), artifactRefs: list('References to attached work.'), ttl: str('When it expires.'), by },
    required: ['messageId', 'from', 'body'],
    run: (ctx, input) => replyToMessage(ctx.db, input.messageId, {
      fromAgent: input.from, body: input.body, kind: input.kind ?? 'reply', artifactRefs: input.artifactRefs ?? [], ttl: input.ttl,
      actor: who(ctx, input), model: ctx.model,
    }),
  },
  {
    name: 'message_inbox', cli: 'message inbox', args: ['agent'], alsoCli: ['message listen'],
    options: { '--all': 'includeAcknowledged', '--expired': 'includeExpired' },
    description: 'Read an agent\'s messages. Call again with since to follow along.',
    props: {
      agent: agentName, includeAcknowledged: bool('Include handled messages.'), includeExpired: bool('Include expired messages.'),
      since: str('Message id.'), ticket: ticketId, limit: int('Default 100.', { minimum: 1, maximum: 1000 }),
    },
    required: ['agent'],
    run: ({ db }, input) => listInbox(db, input.agent, {
      includeAcknowledged: input.includeAcknowledged, includeExpired: input.includeExpired, since: input.since,
      ticketId: input.ticket, limit: input.limit ?? 100,
    }),
  },
  {
    name: 'message_show', cli: 'message show', args: ['messageId'],
    description: 'Show one message.', props: { messageId: str() }, required: ['messageId'],
    run: ({ db }, input) => getMessage(db, input.messageId) ?? missing(`Message not found: ${input.messageId}`),
  },
  {
    name: 'message_ack', cli: 'message ack', args: ['messageId'], write: true,
    description: 'Mark a message as handled.', props: { messageId: str(), agent: agentName, by }, required: ['messageId', 'agent'],
    run: (ctx, input) => acknowledgeMessage(ctx.db, input.messageId, { agent: input.agent, actor: who(ctx, input), model: ctx.model }),
  },
  {
    name: 'message_conversation', cli: 'message conversation', args: ['threadId'],
    description: 'Read a whole conversation.', props: { threadId: str(), agent: agentName }, required: ['threadId', 'agent'],
    run: ({ db }, input) => listConversation(db, input.threadId, { agentId: input.agent }),
  },
];

/* --------------------------------- registry ------------------------------- */

const WRITE_PROPS = {
  requestId: str('Reuse the same value when retrying, so the change is made only once.'),
  ifRevision: str('Only make the change if the board is still at this revision.'),
  model: str('The model doing the work, shown in history.'),
};

export const OPERATIONS = Object.freeze(defs.map((def) => Object.freeze({
  args: [], options: {}, skip: {}, files: {}, required: [], write: false, destructive: false, ...def,
  props: Object.freeze({ ...def.props, ...(def.write ? WRITE_PROPS : {}) }),
})));

const byName = new Map(OPERATIONS.map((operation) => [operation.name, operation]));

export function getOperation(name) {
  return byName.get(name) ?? null;
}

export function inputSchema(operation, extra = {}) {
  return {
    type: 'object',
    properties: { ...operation.props, ...extra },
    ...(operation.required.length ? { required: [...operation.required] } : {}),
    additionalProperties: false,
  };
}

/** Check input against the small part of JSON Schema that operations use. */
export function validateInput(operation, input) {
  if (!input || typeof input !== 'object' || Array.isArray(input)) invalid('arguments must be an object');
  for (const name of operation.required) {
    if (input[name] === undefined || input[name] === null || input[name] === '') invalid(`${name} is required`);
  }
  for (const [name, value] of Object.entries(input)) {
    const schema = Object.hasOwn(operation.props, name) ? operation.props[name] : null;
    if (!schema) invalid(`unknown argument: ${name}`);
    if (value === undefined || !schema.type) continue;
    const ok = {
      string: () => typeof value === 'string',
      boolean: () => typeof value === 'boolean',
      integer: () => Number.isInteger(value) && value >= (schema.minimum ?? -Infinity) && value <= (schema.maximum ?? Infinity),
      array: () => Array.isArray(value) && (schema.items?.type !== 'string' || value.every((item) => typeof item === 'string')),
      object: () => value !== null && typeof value === 'object' && !Array.isArray(value),
    }[schema.type]();
    if (!ok) {
      const range = schema.minimum !== undefined ? ` from ${schema.minimum} to ${schema.maximum}` : '';
      invalid(`${name} must be ${schema.type === 'array' && schema.items?.type === 'string' ? 'a list of strings' : `a valid ${schema.type}${range}`}`);
    }
    if (schema.enum && !schema.enum.includes(value)) invalid(`${name} must be one of: ${schema.enum.join(', ')}`);
  }
  if (operation.props.ids && !input.ids.length) invalid('ids must not be empty');
  return input;
}

/**
 * Validate and run one operation. Request ids and revision checks go through
 * the same mutation context the CLI uses, so events record them identically.
 */
export function runOperation(name, ctx, input = {}) {
  const operation = getOperation(name) ?? missing(`Unknown operation: ${name}`);
  validateInput(operation, input);
  const { requestId, ifRevision, model, ...rest } = input;
  if (!operation.write) return operation.run(ctx, rest);
  // A no-op write never reaches the store's own check, so check up front too.
  if (ifRevision) {
    const actual = workspaceRevision(ctx.scopeDir);
    if (actual !== ifRevision) {
      throw new ScopeCliError('workspace revision is stale', { code: 'STALE_REVISION', retryable: true, details: { expected: ifRevision, actual } });
    }
  }
  setMutationContext({ requestId: requestId ?? null, requestCommand: operation.cli ?? operation.name, ifRevision: ifRevision ?? null });
  try {
    return operation.run({ ...ctx, model: model ?? ctx.model ?? null }, rest);
  } finally {
    setMutationContext(null);
  }
}

/** The short form of a ticket used in lists, so a big board stays readable. */
export function compactTicket(ticket) {
  const { id, type, title, status, priority, parent_id, assignee, branch, pr_url, labels, progress, execution } = ticket;
  const short = { id, type, title, status, priority };
  for (const [key, value] of Object.entries({ parent_id, assignee, branch, pr_url, progress })) if (value) short[key] = value;
  if (labels?.length) short.labels = labels;
  if (execution?.lease) short.claimedBy = execution.lease.agent;
  return short;
}

/** Shorten the ticket lists in a result, for operations marked compact. */
export function compactResult(operation, data) {
  if (operation.compact === true) return data.map(compactTicket);
  if (!operation.compact) return data;
  const copy = { ...data };
  for (const field of operation.compact) copy[field] = data[field].map(compactTicket);
  return copy;
}
