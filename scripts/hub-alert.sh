#!/usr/bin/env bash
# Open one GitHub issue for a hub problem, or close it when it is over.
# GitHub notifies the repository's owner. Nothing is posted while it stays open.
#
# Usage: hub-alert.sh open|close "<title>" ["<details>"]   (needs GH_TOKEN, GH_REPO)
set -euo pipefail
ACTION="$1"; TITLE="$2"; BODY="${3:-}"
RUN="${GITHUB_SERVER_URL:-https://github.com}/${GH_REPO}/actions/runs/${GITHUB_RUN_ID:-}"

NUMBER="$(TITLE="$TITLE" gh issue list --state open --label hub-alert --limit 100 --json number,title \
  --jq '[.[] | select(.title == env.TITLE) | .number][0] // empty')"
case "$ACTION" in
  open)
    [[ -n "$NUMBER" ]] && { echo "already open: issue $NUMBER"; exit 0; }
    gh label create hub-alert --color B60205 --description "The hosted hub needs attention" --force
    gh issue create --title "$TITLE" --label hub-alert --body "$BODY"$'\n\n'"Run: $RUN" ;;
  close)
    [[ -z "$NUMBER" ]] && exit 0
    gh issue close "$NUMBER" --comment "Working again. Run: $RUN" ;;
  *) echo "usage: hub-alert.sh open|close <title> [details]" >&2; exit 1 ;;
esac
