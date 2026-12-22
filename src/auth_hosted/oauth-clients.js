/**
 * Who is asking to connect (SCP-356). An app identifies itself in one of two ways:
 *
 *   - Its client id is an https URL of a small JSON document describing it.
 *   - It registered with us first and got an id back (older clients).
 *
 * The URL comes from a stranger, so fetching it must not let them reach
 * anything private: only public addresses, no redirects, a small size limit and
 * a short timeout. The address is checked as the connection is made, so a name
 * that resolves differently the second time gains nothing.
 */
import { lookup } from 'node:dns';
import https from 'node:https';
import { BlockList, isIP } from 'node:net';
import { getRegisteredClient } from './oauth-store.js';

const MAX_BYTES = 16 * 1024;
const TIMEOUT_MS = 5000;
const CACHE_MS = 10 * 60_000;
const MAX_CACHED = 500;
const LOOPBACK = new Set(['localhost', '127.0.0.1', '[::1]']);

const blocked = new BlockList();
for (const [net, bits] of [
  ['0.0.0.0', 8], ['10.0.0.0', 8], ['100.64.0.0', 10], ['127.0.0.0', 8], ['169.254.0.0', 16], ['172.16.0.0', 12],
  ['192.0.0.0', 24], ['192.0.2.0', 24], ['192.88.99.0', 24], ['192.168.0.0', 16], ['198.18.0.0', 15],
  ['198.51.100.0', 24], ['203.0.113.0', 24], ['224.0.0.0', 4], ['240.0.0.0', 4],
]) blocked.addSubnet(net, bits, 'ipv4');
// IPv6: allow only global unicast (2000::/3), minus the ranges that embed or tunnel other addresses.
const globalV6 = new BlockList();
globalV6.addSubnet('2000::', 3, 'ipv6');
for (const [net, bits] of [['2001::', 23], ['2001:db8::', 32], ['2002::', 16], ['3fff::', 20]]) blocked.addSubnet(net, bits, 'ipv6');

export function isPublicAddress(address) {
  const kind = isIP(address);
  if (kind === 4) return !blocked.check(address, 'ipv4');
  return kind === 6 && globalV6.check(address, 'ipv6') && !blocked.check(address, 'ipv6');
}

function publicLookup(hostname, options, callback) {
  lookup(hostname, { ...options, all: true }, (error, addresses) => {
    if (error) return callback(error);
    if (!addresses.length || !addresses.every(({ address }) => isPublicAddress(address))) {
      return callback(new Error('address is not public'));
    }
    if (options.all) return callback(null, addresses);
    callback(null, addresses[0].address, addresses[0].family);
  });
}

function fetchDocument(url) {
  return new Promise((done, fail) => {
    const host = url.hostname.replace(/^\[|\]$/g, '');
    if (isIP(host) && !isPublicAddress(host)) return fail(new Error('address is not public'));
    const req = https.get(url, {
      lookup: publicLookup, agent: false, headers: { Accept: 'application/json', 'User-Agent': 'scope-hub' },
      signal: AbortSignal.timeout(TIMEOUT_MS),
    }, (res) => {
      if (res.statusCode !== 200) { req.destroy(); return fail(new Error(`HTTP ${res.statusCode}`)); }
      const chunks = [];
      let size = 0;
      res.on('data', (chunk) => {
        size += chunk.length;
        if (size > MAX_BYTES) { req.destroy(); fail(new Error('document is too large')); } else chunks.push(chunk);
      });
      res.on('end', () => { try { done(JSON.parse(Buffer.concat(chunks))); } catch { fail(new Error('not valid JSON')); } });
      res.on('error', fail);
    });
    req.on('error', fail);
  });
}

/** Whether an app may ask us to send people back to this address at all. */
export function isAllowedRedirect(uri) {
  if (typeof uri !== 'string' || uri.length > 2000) return false;
  let url;
  try { url = new URL(uri); } catch { return false; }
  if (url.hash || uri.includes('#') || url.username || url.password) return false;
  return url.protocol === 'https:' || (url.protocol === 'http:' && LOOPBACK.has(url.hostname));
}

/** Exact match, except that an app on the person's own computer may use any port. */
export function redirectMatches(registered, requested) {
  if (!isAllowedRedirect(requested)) return false;
  return registered.some((uri) => {
    if (uri === requested) return true;
    let a;
    let b;
    try { a = new URL(uri); b = new URL(requested); } catch { return false; }
    if (a.protocol !== 'http:' || !LOOPBACK.has(a.hostname)) return false;
    a.port = b.port;
    return a.href === b.href;
  });
}

/** A name is shown on the approval page, so keep it short and on one line. */
export const cleanName = (name) => (typeof name === 'string'
  ? name.replace(/[\p{C}\p{Z}]+/gu, ' ').trim().slice(0, 80) : '');

export function isClientUrl(id) {
  if (!id.startsWith('https://') || id.length > 1000) return false;
  let url;
  try { url = new URL(id); } catch { return false; }
  const path = id.slice('https://'.length).replace(/^[^/?#]*/, '').split(/[?#]/)[0];
  return !url.username && !url.password && !id.includes('#') && path.length > 1
    && !path.split('/').some((part) => part === '.' || part === '..');
}

/** Build a lookup. `fetchImpl` is replaced in tests. */
export function createClientDirectory({ pool, fetchImpl = fetchDocument, now = Date.now }) {
  const cache = new Map();
  return async function findClient(id) {
    if (typeof id !== 'string' || !id) return null;
    if (!isClientUrl(id)) return getRegisteredClient(pool, id);
    const cached = cache.get(id);
    if (cached && cached.until > now()) return cached.client;
    const doc = await fetchImpl(new URL(id));
    const methods = [doc?.token_endpoint_auth_method, ...(doc?.token_endpoint_auth_methods_supported ?? [])].filter(Boolean);
    if (doc?.client_id !== id) throw new Error('client_id in the document does not match its address');
    if (methods.length && !methods.includes('none')) throw new Error('this app needs a sign-in method that Scope does not support');
    if (!Array.isArray(doc.redirect_uris) || !doc.redirect_uris.length) throw new Error('redirect_uris is missing');
    const client = {
      id, name: cleanName(doc.client_name) || new URL(id).host, host: new URL(id).host,
      redirectUris: doc.redirect_uris.filter(isAllowedRedirect),
    };
    if (cache.size >= MAX_CACHED) cache.delete(cache.keys().next().value);
    cache.set(id, { client, until: now() + CACHE_MS });
    return client;
  };
}
