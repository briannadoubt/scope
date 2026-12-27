# Hosted Scope hub — phase 1 deploy runbook

Phase 1 deploys the existing Express hub (`src/server.js`) as a **single
single-tenant cloud instance** on Fly.io behind public TLS. The canonical event
log lives in Postgres (SCP-140); the SQLite cache on the instance is disposable.

This is deliberately one machine: the hub's real-time fan-out is an in-process
`EventEmitter` (`src/events.js`) and the replay cache is per-process, so a
second instance would have its own bus and cache. Multi-node is a later epic
(SCP-125). **Do not scale `min_machines_running` past 1 in phase 1.**

Covers: SCP-151 (deploy), SCP-153 (CI/CD), SCP-154 (backup/DR), SCP-155
(logging/health/alerting).

---

## Artifacts

| File | Purpose |
| --- | --- |
| `Dockerfile` | Multi-stage image; builds the `better-sqlite3` native addon, ships a slim runtime. |
| `.dockerignore` | Keeps host `node_modules`/state/secrets out of the build context. |
| `fly.toml` | Single instance, persistent volume for `/data/.scope`, SSE-safe proxy timeouts, `/healthz` check. |
| `.github/workflows/deploy.yml` | Deploys after a release or by hand, then checks the new version is serving boards. |
| `.github/workflows/hub-backup.yml` | Nightly backup, restored into an empty database and checked every time. |
| `.github/workflows/hub-health.yml` | Checks the hub every 15 minutes and opens an issue when it is down. |
| `scripts/backup-hub.sh` / `scripts/restore-hub.sh` | Back up the whole hub database / load it into a new one and check it. |
| `src/observability/logging.js` | Zero-dep JSON structured logger + request-logging middleware. |
| `src/observability/healthz.js` | `/readyz` handler: whether boards can be served, database included. |

---

## Prerequisites

- `flyctl` installed and authenticated (`fly auth login`).
- A Postgres database for the canonical log (Fly Postgres, Neon, Supabase, RDS —
  anything reachable). Have its connection string ready.
- A domain you control for the custom TLS hostname.

---

## First deploy

1. **Edit `fly.toml`** — set `app = "<your-app>"` and `primary_region`.

2. **Create the app and the volume:**
   ```sh
   fly apps create <your-app>
   fly volumes create scope_data --size 1 --region <region>   # matches [mounts].source
   ```

3. **Set secrets** (never commit these — see the secrets table below):
   ```sh
   fly secrets set \
     SCOPE_PG_URL="postgres://user:pass@host:5432/scope?sslmode=require" \
     SCOPE_TOKEN="$(openssl rand -hex 32)"
   ```
   Save the `SCOPE_TOKEN` value — collaborators and the iOS/web client use it as
   the bearer token. (Phase-1 GitHub-OAuth login is SCP-152, owned by the auth
   cluster; this token is the interim/companion credential.)

4. **Deploy:**
   ```sh
   fly deploy --remote-only
   ```

5. **Attach the custom domain + TLS** (Fly issues and renews the cert):
   ```sh
   fly certs add scope.example.com
   # then add the AAAA/A/CNAME records fly prints, and:
   fly certs show scope.example.com   # wait for "Status: Ready"
   ```

6. **Smoke test:**
   ```sh
   curl -fsS https://scope.example.com/readyz             # {"status":"ok","db":"ok",...}
   curl -fsS -H "Authorization: Bearer $SCOPE_TOKEN" \
        https://scope.example.com/api/meta | jq .version
   # SSE survives the proxy (should stay open, emitting hello + keepalives):
   curl -N -H "Authorization: Bearer $SCOPE_TOKEN" https://scope.example.com/events
   ```
   The SSE stream should stay open well past 60s without the proxy closing it —
   that's the `fly.toml` SSE timeout settings doing their job.

---

## CI/CD (SCP-153)

`deploy.yml` runs when `release.yml` finishes publishing a `v*.*.*` tag, or by
hand from the Actions tab. Merging a pull request does not deploy anything.

It waits for the hub's health check, then for `/readyz` to answer with the new
version. If either fails, it opens a "Hub deploy failed" issue.

Required repo secret: **`FLY_API_TOKEN`** (`fly tokens create deploy -x 999999h`,
store under Settings → Secrets → Actions).

### Rollback

```sh
fly releases                       # list releases, find the last-good version
fly releases rollback              # roll back one release
# or pin a known-good image:
fly deploy --image registry.fly.io/<app>:<digest>
```
Rolling back the **image** does not roll back Postgres data — the event log is
append-only, so a rollback simply runs older code against the same log.

---

## Backups

Postgres holds the only copy that counts, and the backup is the whole database.
Boards can be rebuilt from their events, but accounts, owners, members and keys
can't. The files on the hub's own volume are caches and aren't backed up.

Two layers:

- **Fly volume snapshots**: daily, kept 5 days, automatic. Restoring one means
  creating a new volume from it.
- **`hub-backup.yml`**: nightly, to a private bucket outside the database
  machines. Each run restores the file into an empty Postgres and checks that
  every board has an owner and rebuilds from its events. If anything fails, it
  opens a "Hub backup failed" issue.

### Turn on backups and alerts

1. Create a private bucket on any S3-compatible service, with a rule that deletes
   files after 90 days. With `fly storage create`, run it **outside this
   repository**: inside it, Fly also gives the hub the bucket's keys and restarts
   it, and the hub must not be able to delete backups. This repository is public, so
   backups must never be uploaded as workflow artifacts.
2. Create a token that can only open SSH to the database app:
   ```sh
   fly tokens create ssh -a scope-hub-db
   ```
3. In the repository's Actions settings, add the secrets `HUB_DB_SSH_TOKEN`,
   `BACKUP_ACCESS_KEY_ID` and `BACKUP_SECRET_ACCESS_KEY`, and the variables
   `BACKUP_BUCKET` and `BACKUP_ENDPOINT`.
4. Deploy a version of the hub that has `/readyz`.
5. Set the variable `HUB_OPS` to `on`, then run both workflows by hand once.

GitHub turns off scheduled workflows in a public repository after 60 days
without activity, and emails first.

### Restore

```sh
SCOPE_PG_URL="postgres://...new-empty-db..." scripts/restore-hub.sh hub.sql.gz
```

It refuses a database that already has tables, loads everything or nothing, and
runs the same check as the nightly job. Then point the hub at the new database
with `fly secrets set DATABASE_URL=... -a scope-hub`. The hub rebuilds its caches
by itself. Changes made after the backup are lost.

---

## Logging, health & alerting (SCP-155)

- **Logging:** `src/observability/logging.js` emits one JSON object per line to
  stdout/stderr. Fly captures these automatically (`fly logs`). `LOG_LEVEL`
  (env, default `info`) gates verbosity. Optional upgrade to `pino` documented
  in that file's header.
- **`/healthz`** (no sign-in): the process answers. Fly polls it. It leaves the
  database out on purpose: Fly takes the only machine out of service when it
  fails, which would not help with a database problem.
- **`/readyz`** (no sign-in): 200 when boards can be served, 503 when the
  database can't be reached.
- **Alerts:** `hub-health.yml` checks `/readyz` every 15 minutes, opens one issue
  when it is down and closes it when it is back. GitHub can start scheduled runs
  late. For faster alerts, point an uptime service at `/readyz` as well.

---

## Cost and size

Checked 2026-12-21 against [Fly's prices](https://docs.fly.io/about/pricing):

| Part | Monthly |
| --- | --- |
| Hub: one shared-cpu-1x, 512 MB | $3.69 |
| Database: three shared-cpu-1x, 256 MB | $6.57 |
| Four 1 GB volumes | $0.60 |
| **Total** | **$10.86** |

Traffic out is $0.02 per GB, and the first 10 GB of snapshots are free.

**Keep this size for now.** The hub must stay at one machine. The database could
drop from three machines to one and save about $5 a month, but then a single
machine failure would take every online board down until someone restored it.
Raise the database to 512 MB, or the volumes past 1 GB, when either is more than
70% full.

---

## Required secrets / env

| Name | Where | Purpose |
| --- | --- | --- |
| `SCOPE_PG_URL` (or `DATABASE_URL`) | Fly secret | Canonical Postgres event log + cache. Required for the hosted path; `/readyz` probes it. |
| `SCOPE_TOKEN` | Fly secret | Bearer token clients use (interim, before multi-tenant auth is enabled). |
| `SCOPE_JWT_SECRET` | Fly secret | HS256 signing key for session access tokens (≥16 chars; use 48+ hex). One of the three switches that enable multi-tenant auth. |
| `SCOPE_GITHUB_CLIENT_ID` / `SCOPE_GITHUB_CLIENT_SECRET` / `SCOPE_GITHUB_REDIRECT` | Fly secret | GitHub OAuth app for human sign-in. Redirect = `https://<app>.fly.dev/auth/callback`. |
| `SCOPE_SIGNUPS` | `fly.toml` | `open` (the default when unset) lets anyone with a GitHub account sign up. `invite`, as set in this repo's `fly.toml`, only lets in existing accounts and people with an invite link. On a new hub, set it to `open`, sign in once to create your account, then set it back. |
| `FLY_API_TOKEN` | GitHub Actions secret | Lets `deploy.yml` run `fly deploy`. |
| `HUB_DB_SSH_TOKEN`, `BACKUP_ACCESS_KEY_ID`, `BACKUP_SECRET_ACCESS_KEY` | GitHub Actions secrets | Nightly backup. |
| `HUB_OPS`, `BACKUP_BUCKET`, `BACKUP_ENDPOINT` | GitHub Actions variables | Turn on backups and alerts, and where backups go. |
| `LOG_LEVEL` | Fly env (optional) | `debug`/`info`/`warn`/`error`; default `info`. |
| `SCOPE_DIR` | Fly env | Path for the disposable SQLite cache on the volume (`/data/.scope`). |
| `PORT` / `HOST` | Fly env | Internal bind port and `0.0.0.0` host (see integration notes). |
| `SCOPE_CLOUD` | Fly env | Flags the cloud build to disable Bonjour/mTLS/loopback-bypass (see integration notes). |

---

## Enabling multi-tenant auth (ADR 0003)

The hosted hub ships with two auth modes. Out of the box it uses the **interim
single shared `SCOPE_TOKEN`** (fine for a private/solo hub). The **multi-tenant**
mode — per-user GitHub sign-in, session JWTs, and revocable per-user API keys —
activates automatically once all three of these are present (`hostedAuthEnabled`
= cloud **+** Postgres **+** JWT secret):

1. **Postgres** — `SCOPE_PG_URL` set (the auth tables are created on boot,
   idempotently, by `ensureAuthSchema`).
2. **JWT secret** — `fly secrets set SCOPE_JWT_SECRET=$(openssl rand -hex 24)`.
3. **A login provider** — register a GitHub OAuth app and set
   `SCOPE_GITHUB_CLIENT_ID` / `SCOPE_GITHUB_CLIENT_SECRET` /
   `SCOPE_GITHUB_REDIRECT=https://<app>.fly.dev/auth/callback`.
   (Without a provider the hub still runs in multi-tenant mode but only accepts
   API keys — no interactive web login.)

When enabled, the request gate changes from "shared token" to **session JWT
(cookie/Bearer) or per-user API key (`sk_…`)**; the loopback bypass is off, and
the public marketing site is served at `/` with the app behind auth at `/app`.
Until all three are set, the hub keeps using `SCOPE_TOKEN`, so **deploying this
code never breaks a not-yet-provisioned hub**. The local/LAN `scope serve` path
is unaffected in every case (ADR 0003 §5).

**CLI/agent login:** after the hosted hub has a login provider, a user can
authorize the local machine from the browser. The CLI stores the resulting key in
`~/.scope-hub/credentials.json` (never in `.scope/remote.json`), and future
remote operations pick it up automatically:

```bash
scope auth login --remote https://<app>.fly.dev
scope connect --remote https://<app>.fly.dev
scope sync --model "Opus 4.8"
```

`scope apikey create/list/revoke` still exists for explicit key management, and
agents can use the MCP auth tools to start and poll the same browser-approved
flow without receiving the stored secret.
