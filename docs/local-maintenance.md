# Local event storage and recovery

Use a CLI built from this checkout (`node bin/scope.js` from the repository root)
if the installed CLI lacks these commands. Keep a private backup. Recovery files
can contain the full text of tickets, comments, messages and artifacts.

## Choose the operation

- To consolidate **all** local events without changing history, follow the
  [packing and rollback guide](event-log-format.md#optional-local-event-packs).
  Check `scope --json capabilities` for `data.features.localEventPacks` on every
  reader of the directory. Leave live logs loose if any reader lacks support.
- To clean up old migration copies, use `events prune-local` below. This works
  on conventional loose logs under `~/.scope/workspaces`. It requires an
  explicit workspace ID and a matching board key, even if the current directory
  has its own board. It never targets a Git event directory or contacts a hub.
- New `events move-to-local` migrations keep the live log loose and save a
  private, verified two-file snapshot in `backups/repo-events-<time>.pack`.
  Run migrations offline. A divergent target or an unrecognized source stops
  migration so you can inspect it. Keep the entire backup directory.

## Verify and retire redundant copies

Confirm the marker ID in `.scope/workspace.json`, the local path from
`scope events status` and the key from `scope workspace show`. Use a quiet
board. Avoid running during a move, sync, import or editing session.

```sh
scope --json events prune-local "$workspace_id" --key "$key" --dry-run
scope --json events prune-local "$workspace_id" --key "$key" --apply "$plan"
```

Use the first command's `data.plan` as the second command's plan. Review the
counts and `kept` paths first. A changed plan requires another review. The
default checks old `backups/repo-events-<time>` and `events.backup-*` folders.
Optionally name a separate quarantine directory under `~/.scope` with
`--duplicates NAME-duplicate-events-SUFFIX`. Only exact matches to the
canonical live event ID **and bytes** qualify, including numbered copies.
Keep the same options for both commands.

### Historical bridge renewals

Add `--renewals` only for local histories with redundant automatic presence
traffic. This changes the event-set revision. Refresh clients holding an old
revision or a removed watch cursor. A peer with the old events can sync them
back. There are no remote deletions or tombstones.

The selector requires a registered, self-authored Codex or Claude session,
online status, the historical two-minute TTL, unchanged capabilities, metadata
and event version, and a later renewal covering the same expiry. It retains
the first and last samples, expiry boundaries, sign-outs, registrations,
request IDs, transactions, other actors and unknown fields. Concurrent runners
can commit slightly out of timestamp order. A backwards jump over five seconds
starts another run. Historical manual renewals with identical envelopes have
no distinguishing marker, so the original bytes stay in recovery.

Before removal, Scope validates the committed log and compares full replays
in fresh SQLite databases, ignoring only the scratch workspace clock fields.
It checks integrity, foreign keys, board identity and applied count. Active
leases block heartbeat removal. Each short batch holds the SQLite writer lock,
checks the count again, and advances only the cache's applied count. Later
appends are never selected by directory replacement. Repeat the preview after
cleanup and compare the state digest with the original preview.

## Recover without replacing later work

Pruning first writes and reads back a compressed, byte-exact snapshot under
`~/.scope/maintenance-recovery/`. Preserve the filename with its SHA-256
digest. The gzip JSON contains the original log, the names of retired
heartbeats and a mapping from duplicate paths to their identical originals.
Receipts, other files and the live database remain in place. This snapshot
covers the event log only.

```sh
scope --json events extract-local "$archive" "$new_directory"
```

Pass either a maintenance `.json.gz` file or a migration `.pack` directory.
The destination must be new. Extraction verifies the event bytes and replays
into a scratch database. The restored files land under `$new_directory/events`.
Compare by ID and bytes and preserve all later events before restoring anything
to a board. Never overwrite a live directory with a snapshot.

After an interruption, preserve recovery files and any `.scope-retiring-*`
directories. Run `scope doctor` on the project. If the log is verified and
only the cache is stale, `scope doctor --repair` rebuilds it. Make a fresh
preview before resuming. If bytes or board identity disagree, retain every
copy and investigate the discrepancy.
