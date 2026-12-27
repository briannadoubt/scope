/**
 * Which agent holds a ticket. One computer never lets two agents claim the same ticket, but two
 * that were apart can. Once they sync, both claims are in the log: the earlier one stands, and
 * any claim made while it was still held is superseded. Every device decides this the same way.
 */

/** When a lease stopped holding its ticket. An expired one can be closed much later. */
function endOf(row) {
  return row.released_at && row.released_at < row.expires_at ? row.released_at : row.expires_at;
}

/** Ids of the superseded leases among one ticket's lease rows (any order). */
function supersededIds(rows) {
  const ordered = [...rows].sort((a, b) => (
    a.claimed_at < b.claimed_at ? -1 : a.claimed_at > b.claimed_at ? 1 : a.lease_id < b.lease_id ? -1 : 1));
  const superseded = new Set();
  let holder = null;
  for (const row of ordered) {
    if (holder && row.claimed_at < endOf(holder)) superseded.add(row.lease_id);
    else holder = row;
  }
  return superseded;
}

export function supersededLeases(db, ticketId) {
  return supersededIds(db.prepare(
    'SELECT lease_id,claimed_at,expires_at,released_at FROM agent_leases WHERE ticket_id=?').all(ticketId));
}

/** Rows of the leases that currently hold a ticket, for one ticket or the whole board. */
export function activeLeaseRows(db, now = new Date(), ticketId = null) {
  const rows = db.prepare(`SELECT * FROM agent_leases WHERE released_at IS NULL AND expires_at>?
    ${ticketId ? 'AND ticket_id=?' : ''} ORDER BY lease_id`).all(...[now.toISOString(), ticketId].filter(Boolean));
  const byTicket = new Map();
  return rows.filter((row) => {
    if (!byTicket.has(row.ticket_id)) byTicket.set(row.ticket_id, supersededLeases(db, row.ticket_id));
    return !byTicket.get(row.ticket_id).has(row.lease_id);
  });
}
