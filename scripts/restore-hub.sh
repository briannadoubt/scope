#!/usr/bin/env bash
# Load a backup from scripts/backup-hub.sh into an EMPTY database, then check it.
#
# Usage: SCOPE_PG_URL=postgres://...new-empty-db scripts/restore-hub.sh <backup.sql.gz>
#
# Refuses a database that already has tables, so it can't overwrite a live hub.
set -euo pipefail

DUMP="${1:?usage: restore-hub.sh <backup.sql.gz>}"
URL="${SCOPE_PG_URL:?set SCOPE_PG_URL to a new, empty database}"
HERE="$(cd "$(dirname "$0")" && pwd)"
[[ -f "$DUMP" ]] || { echo "[restore] no such file: $DUMP" >&2; exit 1; }

TABLES="$(psql "$URL" -v ON_ERROR_STOP=1 -tAc "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public'")"
if [[ "$TABLES" != "0" ]]; then
  echo "[restore] that database already has $TABLES tables. Use a new, empty one." >&2
  exit 1
fi

# All or nothing: a failed restore leaves the database empty.
gunzip -c "$DUMP" | psql "$URL" -q -v ON_ERROR_STOP=1 --single-transaction > /dev/null
echo "[restore] loaded $DUMP"
SCOPE_PG_URL="$URL" node "$HERE/check-restore.mjs"
