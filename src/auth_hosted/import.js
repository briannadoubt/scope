/**
 * Copying a whole local board to a new online one (SCP-359).
 *
 * Ordinary sync cannot do this: it counts every event against the daily limit and
 * only accepts history written by the caller. An import is a new board nobody else
 * can see until it is finished, so its history can keep the names it already has.
 * It is still held to the plan's storage limit.
 *
 *   GET  /api/imports/limits              what a board may contain
 *   POST /api/imports {name}              start; returns the new board's id
 *   POST /api/imports/:tenantId/events    add events; safe to repeat
 *   POST /api/imports/:tenantId/finish    check the count and open the board
 *   DELETE /api/imports/:tenantId         give up
 */
import express from 'express';
import { serverError } from '../http-errors.js';
import { uploadEvents } from '../pg/store.js';
import { FREE_TIER, getLimits } from '../quota/quota.js';
import { ON_BEHALF_MARKER } from './authz.js';
import { createProject } from './membership.js';
import { archiveProject } from './tenant-board.js';

const MAX_BATCH = 2000;

export function importRouter({ pool, ownerOf }) {
  const router = express.Router();
  const guarded = (handler) => async (req, res) => {
    try { await handler(req, res); } catch (error) { serverError(res, error); }
  };
  const unfinished = async (req, res, next) => {
    try {
      const { rows } = await pool.query('SELECT importing FROM projects WHERE tenant_id=$1 AND archived_at IS NULL', [req.tenantId]);
      if (rows[0]?.importing) return next();
      res.status(409).json({ error: 'this board is not being imported', code: 'NOT_IMPORTING' });
    } catch (error) { serverError(res, error); }
  };

  router.get('/api/imports/limits', (_req, res) => res.json({ storageBytes: FREE_TIER.limit_storage_bytes, batch: MAX_BATCH }));

  router.post('/api/imports', guarded(async (req, res) => {
    const name = req.body?.name;
    if (typeof name !== 'string' || !name.trim()) return res.status(400).json({ error: 'name required' });
    const { tenantId } = await createProject(pool, { name, ownerAccountId: req.principal.accountId, importing: true });
    res.status(201).json({ tenantId });
  }));

  router.post('/api/imports/:tenantId/events', ownerOf, unfinished, guarded(async (req, res) => {
    const events = req.body?.events;
    if (!Array.isArray(events) || events.length > MAX_BATCH) {
      return res.status(400).json({ error: `events must be a list of at most ${MAX_BATCH}` });
    }
    // Names from a local board are kept. Another account's id is not: that would
    // sign their name to history they never wrote.
    const forged = events.find((event) => typeof event?.actor === 'string'
      && (event.actor.includes(ON_BEHALF_MARKER) || (event.actor.startsWith('acct_') && event.actor !== req.principal.accountId)));
    if (forged) {
      return res.status(403).json({ error: `event ${forged.id} is signed by another account (${forged.actor})`, code: 'ACTOR_MISMATCH' });
    }
    const { limit_storage_bytes: limit } = await getLimits(pool, req.tenantId);
    const { rows } = await pool.query('SELECT COALESCE(sum(octet_length(body::text)),0)::bigint AS used FROM events WHERE tenant_id=$1', [req.tenantId]);
    const used = Number(rows[0].used) + Buffer.byteLength(JSON.stringify(events));
    if (used > limit) return res.status(413).json({ error: 'the board is larger than your plan allows', code: 'QUOTA_STORAGE', used, limit });
    let result;
    try { result = await uploadEvents(pool, req.tenantId, events); }
    catch (error) { return res.status(400).json({ error: `could not import: ${error.message}` }); }
    res.json({ count: result.count });
  }));

  router.post('/api/imports/:tenantId/finish', ownerOf, unfinished, guarded(async (req, res) => {
    const { rows } = await pool.query('SELECT count(*)::int AS count FROM events WHERE tenant_id=$1', [req.tenantId]);
    if (rows[0].count !== req.body?.count) {
      return res.status(409).json({ error: `expected ${req.body?.count} events but have ${rows[0].count}`, code: 'COUNT_MISMATCH' });
    }
    await pool.query('UPDATE projects SET importing=false WHERE tenant_id=$1', [req.tenantId]);
    res.json({ tenantId: req.tenantId, count: rows[0].count });
  }));

  router.delete('/api/imports/:tenantId', ownerOf, unfinished, guarded(async (req, res) => {
    res.json(await archiveProject(pool, req.tenantId));
  }));
  return router;
}
