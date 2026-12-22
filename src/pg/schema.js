/**
 * Multi-tenant Postgres schema for the hosted node (SCP-140).
 *
 * Two layers, mirroring the local SQLite design (ADR 0001/0002, SCP-124):
 *
 *  1. `events` — the canonical append-only log. One row per event; the full
 *     envelope is stored verbatim in `body` (so replay reconstructs the exact
 *     event object), with tenant_id/event_id/ts/kind extracted for keys and
 *     ordering. Upload is INSERT ... ON CONFLICT DO NOTHING, which reproduces
 *     the file-union + idempotency that ULID filenames give the local store.
 *
 *  2. cache tables — `workspace`, `tickets`, `ticket_relations`,
 *     `ticket_comments`, `ticket_history` — the disposable projection that
 *     `replayInto` rebuilds (the Postgres port lands in SCP-141). Every table
 *     carries `tenant_id`; a project IS a tenant (the sync/sharing boundary,
 *     ADR 0003). Row-Level Security keyed on tenant_id is SCP-144.
 *
 * `ensureSchema` is idempotent (CREATE ... IF NOT EXISTS), safe to run on boot.
 */

export const SCHEMA_SQL = /* sql */ `
-- canonical event log -----------------------------------------------------
CREATE TABLE IF NOT EXISTS events (
  tenant_id  text  NOT NULL,
  event_id   text  NOT NULL,            -- ULID (the event envelope id)
  ts         text  NOT NULL,            -- ISO string, kept verbatim for compareEvents fidelity
  kind       text  NOT NULL,
  body       jsonb NOT NULL,            -- the full event envelope {v,id,ts,actor,model?,kind,payload}
  PRIMARY KEY (tenant_id, event_id)
);
-- canonical-order reads within a tenant (ts then id, matching compareEvents)
CREATE INDEX IF NOT EXISTS idx_events_canonical ON events (tenant_id, ts, event_id);
-- server-assigned insertion order (SCP-226): the sync PULL orders + filters by
-- this monotonic seq, not the event ULID, so a multi-writer push of an event
-- with a low ULID that arrives AFTER a puller's cursor is never skipped. The
-- ULID stays the identity/merge key; seq is only the changefeed cursor.
ALTER TABLE events ADD COLUMN IF NOT EXISTS seq bigserial;
CREATE INDEX IF NOT EXISTS idx_events_seq ON events (tenant_id, seq);

-- replayed cache: workspace singleton (one per tenant/project) -------------
CREATE TABLE IF NOT EXISTS workspace (
  tenant_id          text PRIMARY KEY,
  key                text NOT NULL,
  name               text NOT NULL,
  description        text NOT NULL DEFAULT '',
  overview           text NOT NULL DEFAULT '',
  next_ticket_number integer NOT NULL DEFAULT 1,
  created_at         text NOT NULL,
  updated_at         text NOT NULL
);

-- replayed cache: tickets --------------------------------------------------
CREATE TABLE IF NOT EXISTS tickets (
  tenant_id   text NOT NULL,
  id          text NOT NULL,            -- display id "KEY-N"
  uid         text NOT NULL,            -- ULID identity (stable across renumber)
  number      integer NOT NULL,
  type        text NOT NULL,
  title       text NOT NULL,
  description text NOT NULL DEFAULT '',
  status      text NOT NULL,
  priority    text NOT NULL,
  parent_id   text,
  branch      text,
  pr_url      text,
  assignee    text,
  labels      jsonb NOT NULL DEFAULT '[]'::jsonb,
  rank        double precision,         -- user-defined ordering within a column (SCP-243)
  created_at  text NOT NULL,
  updated_at  text NOT NULL,
  PRIMARY KEY (tenant_id, id)
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_tickets_uid    ON tickets (tenant_id, uid);
CREATE INDEX        IF NOT EXISTS idx_tickets_status ON tickets (tenant_id, status);
CREATE INDEX        IF NOT EXISTS idx_tickets_parent ON tickets (tenant_id, parent_id);
-- SCP-243: rank for existing tenant tables created before the column landed.
ALTER TABLE tickets ADD COLUMN IF NOT EXISTS rank double precision;

-- replayed cache: relations (both directions materialized, as in SQLite) ---
CREATE TABLE IF NOT EXISTS ticket_relations (
  tenant_id      text NOT NULL,
  from_ticket_id text NOT NULL,
  to_ticket_id   text NOT NULL,
  type           text NOT NULL,
  created_at     text NOT NULL,
  PRIMARY KEY (tenant_id, from_ticket_id, to_ticket_id, type)
);

-- replayed cache: comments -------------------------------------------------
CREATE TABLE IF NOT EXISTS ticket_comments (
  id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  tenant_id  text NOT NULL,
  ticket_id  text NOT NULL,
  author     text,
  body       text NOT NULL,
  created_at text NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_comments_ticket ON ticket_comments (tenant_id, ticket_id);

-- replayed cache: field history (changed_by carries rendered attribution) --
CREATE TABLE IF NOT EXISTS ticket_history (
  id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  tenant_id  text NOT NULL,
  ticket_id  text NOT NULL,
  field      text NOT NULL,
  old_value  text,
  new_value  text,
  changed_by text,
  changed_at text NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_history_ticket ON ticket_history (tenant_id, ticket_id);

-- replayed cache: agent-authored HTML artifacts ---------------------------
CREATE TABLE IF NOT EXISTS ticket_artifacts (
  tenant_id  text NOT NULL,
  id         text NOT NULL,
  ticket_id  text NOT NULL,
  name       text NOT NULL,
  mime_type  text NOT NULL,
  content    text NOT NULL,
  size_bytes integer NOT NULL,
  created_at text NOT NULL,
  updated_at text NOT NULL,
  PRIMARY KEY (tenant_id, id)
);
CREATE INDEX IF NOT EXISTS idx_artifacts_ticket ON ticket_artifacts (tenant_id, ticket_id, updated_at);

-- replayed cache: agent execution coordination ---------------------------
CREATE TABLE IF NOT EXISTS agent_contracts (
  tenant_id text NOT NULL, ticket_id text NOT NULL, acceptance jsonb NOT NULL DEFAULT '[]',
  constraints jsonb NOT NULL DEFAULT '[]', verification_commands jsonb NOT NULL DEFAULT '[]',
  required_capabilities jsonb NOT NULL DEFAULT '[]', policy jsonb NOT NULL DEFAULT '{}',
  plan_version integer NOT NULL DEFAULT 0, updated_at text NOT NULL,
  PRIMARY KEY (tenant_id,ticket_id)
);
CREATE TABLE IF NOT EXISTS agent_leases (
  tenant_id text NOT NULL, lease_id text NOT NULL, ticket_id text NOT NULL, agent text NOT NULL,
  capabilities jsonb NOT NULL DEFAULT '[]', worktree text, branch text, base_sha text,
  files jsonb NOT NULL DEFAULT '[]', claimed_at text NOT NULL, heartbeat_at text NOT NULL,
  expires_at text NOT NULL, released_at text, release_reason text,
  PRIMARY KEY (tenant_id,lease_id)
);
ALTER TABLE agent_leases ADD COLUMN IF NOT EXISTS resources jsonb NOT NULL DEFAULT '[]';
CREATE INDEX IF NOT EXISTS idx_agent_leases_ticket ON agent_leases (tenant_id,ticket_id,expires_at);
CREATE TABLE IF NOT EXISTS agent_attempts (
  tenant_id text NOT NULL, attempt_id text NOT NULL, ticket_id text NOT NULL, lease_id text,
  agent text NOT NULL, status text NOT NULL, started_at text NOT NULL, finished_at text,
  summary text, failure text, evidence jsonb NOT NULL DEFAULT '[]', verification jsonb NOT NULL DEFAULT '[]',
  PRIMARY KEY (tenant_id,attempt_id)
);
CREATE TABLE IF NOT EXISTS agent_discoveries (
  tenant_id text NOT NULL, discovery_id text NOT NULL, ticket_id text NOT NULL, type text NOT NULL,
  body text NOT NULL, data jsonb NOT NULL DEFAULT '{}', author text, created_at text NOT NULL,
  PRIMARY KEY (tenant_id,discovery_id)
);
CREATE TABLE IF NOT EXISTS agent_plans (
  tenant_id text NOT NULL, ticket_id text NOT NULL, version integer NOT NULL, body text NOT NULL,
  reason text, actor text, created_at text NOT NULL, PRIMARY KEY (tenant_id,ticket_id,version)
);
CREATE TABLE IF NOT EXISTS agent_conflicts (
  tenant_id text NOT NULL, conflict_id text NOT NULL, ticket_id text NOT NULL, field text NOT NULL,
  base_revision text NOT NULL, event_ids jsonb NOT NULL, values_json jsonb NOT NULL,
  detected_at text NOT NULL, resolved_at text, resolution jsonb,
  PRIMARY KEY (tenant_id,conflict_id)
);
CREATE INDEX IF NOT EXISTS idx_agent_conflicts_ticket ON agent_conflicts (tenant_id,ticket_id,resolved_at);
CREATE TABLE IF NOT EXISTS agent_registry (
  tenant_id text NOT NULL, agent_id text NOT NULL, display_name text NOT NULL, provider text,
  capabilities jsonb NOT NULL DEFAULT '[]', metadata jsonb NOT NULL DEFAULT '{}',
  status text NOT NULL DEFAULT 'online', registered_at text NOT NULL,
  last_seen_at text NOT NULL, expires_at text NOT NULL,
  PRIMARY KEY (tenant_id,agent_id)
);
CREATE INDEX IF NOT EXISTS idx_agent_registry_presence ON agent_registry (tenant_id,expires_at,status);
CREATE TABLE IF NOT EXISTS agent_messages (
  tenant_id text NOT NULL, message_id text NOT NULL, ticket_id text,
  from_agent text NOT NULL, to_agent text NOT NULL, kind text NOT NULL, body text NOT NULL,
  artifact_refs jsonb NOT NULL DEFAULT '[]', thread_id text NOT NULL, reply_to text,
  correlation_id text, created_at text NOT NULL, expires_at text, acked_at text, acked_by text,
  PRIMARY KEY (tenant_id,message_id)
);
CREATE INDEX IF NOT EXISTS idx_agent_messages_inbox
  ON agent_messages (tenant_id,to_agent,acked_at,expires_at,created_at,message_id);
CREATE INDEX IF NOT EXISTS idx_agent_messages_thread
  ON agent_messages (tenant_id,thread_id,created_at,message_id);
`;

/** Whether every table, column and index SCHEMA_SQL makes is already there. */
async function schemaReady(db) {
  return (await db.query(`
      SELECT to_regclass('public.events')           IS NOT NULL
         AND to_regclass('public.workspace')        IS NOT NULL
         AND to_regclass('public.tickets')          IS NOT NULL
         AND to_regclass('public.ticket_relations') IS NOT NULL
         AND to_regclass('public.ticket_comments')  IS NOT NULL
         AND to_regclass('public.ticket_history')   IS NOT NULL
         AND to_regclass('public.ticket_artifacts') IS NOT NULL
         AND to_regclass('public.agent_conflicts') IS NOT NULL
         AND to_regclass('public.agent_messages') IS NOT NULL
         AND to_regclass('public.idx_agent_messages_inbox') IS NOT NULL
         AND to_regclass('public.idx_history_ticket') IS NOT NULL
         AND to_regclass('public.idx_events_seq')   IS NOT NULL
         AND EXISTS (
           SELECT 1
           FROM information_schema.columns
           WHERE table_schema = 'public'
             AND table_name = 'tickets'
             AND column_name = 'rank'
         ) AS ok`)).rows[0].ok === true;
}

/**
 * Create every table/index if absent. Idempotent; safe on every boot.
 *
 * Wrapped in a transaction-scoped pg advisory lock so concurrent callers
 * (e.g. parallel test files sharing one database) serialize the DDL instead of
 * racing on `CREATE TABLE IF NOT EXISTS` — which can otherwise transiently fail
 * with "tuple concurrently updated" in the catalog (SCP-162). The lock is taken
 * on a dedicated client so BEGIN/lock/DDL/COMMIT share one connection.
 */
export async function ensureSchema(clientOrPool) {
  const isPool =
    typeof clientOrPool.connect === 'function' &&
    typeof clientOrPool.totalCount === 'number'; // a Pool, not a pooled Client

  // Zero-DDL fast path (SCP-194): all six tables + the last-declared index
  // present means the whole batch already ran — skip it. Concurrent boots
  // re-running even IF-NOT-EXISTS DDL churn catalog locks against live data
  // writes. NOTE: when adding DDL here, extend this probe to the newest object.
  if (await schemaReady(clientOrPool).catch(() => false)) return;

  for (let attempt = 1; ; attempt++) {
    const db = isPool ? await clientOrPool.connect() : clientOrPool;
    try {
      await db.query('BEGIN');
      // Stable advisory lock serializes concurrent ensureSchema DDL.
      await db.query('SELECT pg_advisory_xact_lock(826349001)');
      // Someone else may have finished it while this waited for the lock.
      if (!(await schemaReady(db))) await db.query(SCHEMA_SQL);
      await db.query('COMMIT');
      return;
    } catch (err) {
      try { await db.query('ROLLBACK'); } catch {}
      // The advisory lock can't prevent this DDL from deadlocking (40P01) with a
      // *different* tenant's concurrent data writes on shared tables (parallel
      // test files share one DB), nor a serialization failure (40001). Both are
      // transient — back off and retry (SCP-162).
      if ((err.code === '40P01' || err.code === '40001') && attempt < 6) {
        await new Promise((r) => setTimeout(r, 25 * attempt));
        continue;
      }
      throw err;
    } finally {
      if (isPool) db.release();
    }
  }
}

/** Drop everything (tests only). */
export async function dropSchema(clientOrPool) {
  await clientOrPool.query(`
    DROP TABLE IF EXISTS agent_messages, agent_registry, agent_conflicts, agent_plans, agent_discoveries, agent_attempts, agent_leases, agent_contracts,
                         ticket_artifacts, ticket_history, ticket_comments, ticket_relations,
                         tickets, workspace, events CASCADE;
  `);
}
