#!/usr/bin/env bash
# Succeed once the hub can serve boards (its database included).
# Usage: check-hub.sh <url> [attempts] [expected-version]     10 s between tries
set -euo pipefail
URL="$1"; TRIES="${2:-3}"; WANT="${3:-}"
for ((i = 1; i <= TRIES; i++)); do
  BODY="$(curl -fsS -m 10 "$URL/readyz" 2>&1)" && {
    if [[ -z "$WANT" || "$BODY" == *"\"version\":\"$WANT\""* ]]; then echo "ready: $BODY"; exit 0; fi
  }
  echo "try $i of $TRIES: $BODY"
  if ((i < TRIES)); then sleep 10; fi
done
exit 1
