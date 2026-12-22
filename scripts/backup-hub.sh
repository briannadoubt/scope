#!/usr/bin/env bash
# Back up the hosted hub's whole Postgres database to one compressed file.
#
# The whole database, not just `events`: boards can be rebuilt from their
# events, but accounts, board owners and members, and keys can't.
#
# Usage: scripts/backup-hub.sh <output.sql.gz>
#   HUB_DB_APP=scope-hub-db   dump inside that Fly Postgres app over SSH, or
#   SCOPE_PG_URL=postgres://  dump with the local pg_dump (or DATABASE_URL)
#   HUB_DB_NAME               database name for HUB_DB_APP (default: scope_hub)
#
# Restore with scripts/restore-hub.sh. See docs/deploy.md.
set -euo pipefail

OUT="${1:?usage: backup-hub.sh <output.sql.gz>}"
URL="${SCOPE_PG_URL:-${DATABASE_URL:-}}"
FLAGS="--no-owner --no-privileges"
umask 077
PART="${OUT}.part"
trap 'rm -f "$PART"' EXIT

if [[ -n "${HUB_DB_APP:-}" ]]; then
  DB="${HUB_DB_NAME:-scope_hub}"
  [[ "$DB" =~ ^[A-Za-z0-9_-]+$ ]] || { echo "[backup] bad HUB_DB_NAME" >&2; exit 1; }
  # Port 5432 always reaches the primary; a replica could be behind.
  # The password stays on the database machine. base64 keeps the SSH session
  # from altering the bytes; pipefail makes a failed dump fail the command.
  # flyctl prints notices to stdout, so keep only what is between the markers.
  REMOTE="set -o pipefail; echo BEGIN-DUMP; PGPASSWORD=\$OPERATOR_PASSWORD pg_dump -h localhost -p 5432 -U postgres $FLAGS $DB | gzip -9 | base64 && echo && echo END-DUMP"
  flyctl ssh console -a "$HUB_DB_APP" -q --pty=false -C "bash -c '$REMOTE'" \
    | tr -d '\r' | sed -n '/^BEGIN-DUMP$/,/^END-DUMP$/p' | sed '/-DUMP$/d' | base64 -d > "$PART"
elif [[ -n "$URL" ]]; then
  # shellcheck disable=SC2086
  pg_dump $FLAGS "$URL" | gzip -9 > "$PART"
else
  echo "[backup] set HUB_DB_APP or SCOPE_PG_URL" >&2
  exit 1
fi

# A dump that was cut short has no closing line.
if ! gunzip -c "$PART" | tail -n 20 | grep -q "PostgreSQL database dump complete"; then
  echo "[backup] the dump is incomplete" >&2
  exit 1
fi
mv "$PART" "$OUT"
echo "[backup] wrote $OUT ($(wc -c < "$OUT" | tr -d ' ') bytes)"
