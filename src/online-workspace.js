/**
 * An online board shown by the web UI on this computer (SCP-360).
 *
 * The local hub keeps no copy. Each request for the board is passed to its hosted
 * hub with this computer's sign-in attached, which the browser never sees, and
 * the hosted hub's change events are repeated to local viewers.
 */
import { Readable } from 'node:stream';
import { emitChange } from './events.js';
import { readCredential } from './remote-config.js';
import { connectSse } from './sse-client.js';

const PASSED_HEADERS = [
  'content-type', 'content-disposition', 'cache-control', 'etag', 'referrer-policy', 'x-content-type-options',
];

/** `board` is { url, project }. Returns a WorkspaceManager entry whose `db` is null. */
export function openOnlineWorkspace({ id, scopeDir, label, board }) {
  const url = board.url.replace(/\/+$/, '');
  let stream = null;
  let usedKey = null;
  let closed = false;
  let detailsTimer = null;

  const entry = {
    id, scope_dir: scopeDir, label, db: null, watcher: null,
    online: {
      url, project: board.project,
      status: 'connecting', // connecting | connected | offline | signed_out | no_access
      key: null, name: null, role: null,
    },
    binding: () => ({ url, project: board.project, key: readCredential(url) }),
    checkSignIn,
    refresh,
    reconnect: connect,
    close() { closed = true; clearTimeout(detailsTimer); stream?.close(); },
  };

  function update(changes) {
    if (closed || Object.entries(changes).every(([key, value]) => entry.online[key] === value)) return;
    Object.assign(entry.online, changes);
    emitChange({ type: 'workspace.updated', workspace: id });
  }

  async function refresh() {
    if (!usedKey) return update({ status: 'signed_out' });
    try {
      const res = await fetch(`${url}/api/workspaces`, {
        headers: { Authorization: `Bearer ${usedKey}` }, signal: AbortSignal.timeout(15_000), redirect: 'error',
      });
      if (res.status === 401) return update({ status: 'signed_out' });
      if (!res.ok) return update({ status: 'offline' });
      const found = (await res.json()).find((item) => item.id === board.project);
      if (!found) return update({ status: 'no_access', role: null });
      return update({ status: 'connected', key: found.key, name: found.name, role: found.role });
    } catch { return update({ status: 'offline' }); }
  }

  function connect() {
    stream?.close();
    stream = null;
    usedKey = readCredential(url);
    if (!usedKey) return update({ status: 'signed_out' });
    stream = connectSse(`${url}/events`, {
      token: usedKey,
      query: { workspace: board.project },
      onOpen: refresh,
      onError: (error) => {
        // The hub refused: find out whether it is the sign-in or this board. (It
        // answers 404, not 403, for a board the account may not know about.)
        if (/HTTP 4\d\d/.test(error.message)) refresh();
        else update({ status: 'offline' });
      },
      onEvent: ({ event, data }) => {
        if (event !== 'change' || !data || typeof data !== 'object') return;
        emitChange({ ...data, workspace: id, source: 'online' });
        // The change may have been to the board's own name or our role.
        if (data.type !== 'presence' && !detailsTimer) {
          detailsTimer = setTimeout(() => { detailsTimer = null; refresh(); }, 2000);
          detailsTimer.unref();
        }
      },
    });
  }

  /** Pick up a sign-in made with `scope auth login` while this was running. */
  function checkSignIn() {
    if (readCredential(url) !== usedKey) connect();
  }

  connect();
  return entry;
}

/** Pass a request for an online board to its hub, and stream back the reply. */
export async function forwardToHub(entry, req, res, { path = req.originalUrl, method = req.method, body = req.body } = {}) {
  const { url, project, key } = entry.binding();
  if (!key) {
    return res.status(401).json({ error: `Not signed in to ${url}. Run: scope auth login --remote ${url}`, code: 'HUB_SIGNED_OUT' });
  }
  const target = new URL(path, url);
  if (target.origin !== new URL(url).origin) return res.status(400).json({ error: 'bad path' });
  target.searchParams.delete('workspace');
  target.searchParams.delete('project');
  const headers = { Authorization: `Bearer ${key}`, 'X-Scope-Workspace': project };
  if (req.get('x-scope-model')) headers['X-Scope-Model'] = req.get('x-scope-model');
  const init = { method, headers, redirect: 'error' };
  if (!['GET', 'HEAD'].includes(method)) {
    headers['Content-Type'] = 'application/json';
    init.body = JSON.stringify(body ?? {});
  }
  const stop = new AbortController();
  res.on('close', () => stop.abort());
  let reply;
  try {
    reply = await fetch(target, { ...init, signal: stop.signal });
  } catch {
    if (!res.headersSent) res.status(502).json({ error: `Could not reach the online board at ${url}.`, code: 'HUB_UNREACHABLE' });
    return undefined;
  }
  res.status(reply.status);
  for (const name of PASSED_HEADERS) if (reply.headers.get(name)) res.setHeader(name, reply.headers.get(name));
  const type = reply.headers.get('content-type') ?? '';
  if (!/^(application\/json|text\/event-stream)/.test(type)) {
    // Pages from the hub must not run as this local site, whatever the hub says.
    res.removeHeader('X-Frame-Options');
    res.setHeader('Content-Security-Policy', ARTIFACT_POLICY);
  }
  if (!reply.body) return res.end();
  Readable.fromWeb(reply.body).on('error', () => res.destroy()).pipe(res);
  return undefined;
}

/** Artifacts may run their own scripts, but alone: no network, forms or parent page. */
export const ARTIFACT_POLICY = "sandbox allow-scripts; default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
  + "img-src data: blob:; font-src data:; connect-src 'none'; media-src data: blob:; "
  + "object-src 'none'; frame-src 'none'; child-src 'none'; form-action 'none'; "
  + "base-uri 'none'; frame-ancestors 'self'";
