/**
 * Hosted account tools (SCP-356): the MCP versions of `scope projects`,
 * `scope alias` and `scope apikey`. They only exist on the hosted server.
 *
 * `access` is the permission a connection needs. Creating a key needs `admin`:
 * a key is full access to the account, so a read or write connection must never
 * be able to turn itself into one.
 *
 * ctx is { pool, accountId, restrictedTo } and board tools also get { tenantId, role }.
 */
import { ScopeCliError } from '../protocol.js';
import { createApiKey, listApiKeys, revokeApiKey } from '../auth_hosted/apikeys.js';
import { claimAlias, listAliases, removeAlias } from '../auth_hosted/membership.js';
import { createProjectBoard, listProjectBoards } from '../auth_hosted/tenant-board.js';

const refuse = (message, code = 'FORBIDDEN_ROLE') => { throw new ScopeCliError(message, { code }); };
const text = (description) => ({ type: 'string', description });

const defs = [
  {
    name: 'boards', cli: 'projects list', access: 'read',
    description: 'List the online boards you can use, with your role on each. Use an id or key from here as `board` in other tools.',
    async run({ pool, accountId, restrictedTo }) {
      return (await listProjectBoards(pool, accountId))
        .filter((board) => !restrictedTo || board.id === restrictedTo)
        .map(({ id, key, name, role }) => ({ id, key, name, role }));
    },
  },
  {
    name: 'board_create', cli: 'projects create', access: 'write', write: true,
    description: 'Create an online board. You become its owner.',
    props: { name: text('Board name.'), key: text('Ticket prefix, 2 to 10 letters or digits. Made from the name when omitted.') },
    required: ['name'],
    async run({ pool, accountId, restrictedTo }, { name, key }) {
      if (restrictedTo) refuse('This connection is limited to one board, so it cannot create another.');
      if (key !== undefined && !/^[A-Za-z][A-Za-z0-9]{1,9}$/.test(key)) refuse('key must be 2 to 10 letters or digits, starting with a letter', 'INVALID_ARGUMENT');
      const board = await createProjectBoard(pool, { accountId, name, key });
      return { id: board.tenantId, key: board.key, name: board.name, role: 'owner' };
    },
  },
  {
    name: 'alias_list', cli: 'alias list', access: 'read', board: 'viewer',
    description: 'List which names in a board\'s history belong to which account.',
    run: ({ pool, tenantId }) => listAliases(pool, tenantId),
  },
  {
    name: 'alias_claim', cli: 'alias claim', access: 'write', write: true, board: 'member',
    description: 'Claim a name, such as "bri", so history made under it on a computer counts as yours on this board.',
    props: { name: text('The name to claim.'), force: { type: 'boolean', description: 'Take it over from another account. Owners only.' } },
    required: ['name'],
    async run({ pool, tenantId, accountId, role }, { name, force }) {
      if (force && role !== 'owner') refuse('Only an owner can take over a claimed name.');
      return claimAlias(pool, { tenantId, alias: name, accountId, force: !!force });
    },
  },
  {
    name: 'alias_remove', cli: 'alias remove', access: 'write', write: true, destructive: true, board: 'member',
    description: 'Remove a claimed name. Owners can remove anyone\'s.',
    props: { name: text('The name to remove.') },
    required: ['name'],
    async run({ pool, tenantId, accountId, role }, { name }) {
      const mine = (await listAliases(pool, tenantId)).some((alias) => alias.alias === name && alias.account_id === accountId);
      if (!mine && role !== 'owner') refuse('Only an owner can remove another account\'s name.');
      await removeAlias(pool, { tenantId, alias: name });
      return { removed: name };
    },
  },
  {
    name: 'apikey_list', cli: 'apikey list', access: 'admin',
    description: 'List your API keys. Secrets are never shown.',
    run: ({ pool, accountId }) => listApiKeys(pool, accountId),
  },
  {
    name: 'apikey_create', cli: 'apikey create', access: 'admin', write: true,
    description: 'Create an API key with full access to your account. The secret is shown only once, in this result.',
    props: { name: text('A label, such as "ci".') },
    required: ['name'],
    async run({ pool, accountId, restrictedTo }, { name }) {
      if (restrictedTo) refuse('This connection is limited to one board, and an API key would reach all of them.');
      const { id, plaintext } = await createApiKey(pool, { accountId, name });
      return { id, name, key: plaintext };
    },
  },
  {
    name: 'apikey_revoke', cli: 'apikey revoke', access: 'admin', write: true, destructive: true,
    description: 'Revoke one of your API keys. Anything using it stops working.',
    props: { id: text('Key id, from apikey_list.') },
    required: ['id'],
    async run({ pool, accountId }, { id }) {
      if (!await revokeApiKey(pool, id, { accountId })) refuse(`No active key: ${id}`, 'NOT_FOUND');
      return { revoked: id };
    },
  },
];

export const ACCOUNT_TOOLS = Object.freeze(defs.map((def) => Object.freeze({ props: {}, required: [], ...def })));
