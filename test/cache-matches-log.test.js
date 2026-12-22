import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { openDb } from '../src/db.js';
import { eventsDir, readAllEvents } from '../src/event-store.js';
import { replayInto } from '../src/replay.js';
import { addComment, addRelation, createTicket, putArtifact, updateTicket } from '../src/repo.js';

const TABLES = ['tickets', 'ticket_history', 'ticket_comments', 'ticket_relations', 'ticket_artifacts'];
const rows = (db) => Object.fromEntries(TABLES.map((name) => [name, db.prepare(`SELECT * FROM ${name}`).all()
  // Comment and history rows are numbered by the cache itself, not by the log.
  .map(({ id, ...row }) => (Number.isInteger(id) ? row : { id, ...row })).sort((a, b) => JSON.stringify(a).localeCompare(JSON.stringify(b)))]));

test('a cache rebuilt from the log is identical to the live one, times included', () => {
  const root = mkdtempSync(join(tmpdir(), 'scope-cache-'));
  const scopeDir = join(root, '.scope');
  const db = openDb(scopeDir);
  const RealDate = globalThis.Date;
  try {
    // Every look at the clock gives a later time, so no two can match by luck.
    let clock = RealDate.now();
    globalThis.Date = class extends RealDate {
      constructor(...args) { super(...(args.length ? args : [clock += 7])); }
      static now() { clock += 7; return clock; }
    };
    const one = createTicket(db, { type: 'story', title: 'One', actor: 'claude' });
    const two = createTicket(db, { type: 'bug', title: 'Two' });
    updateTicket(db, one.id, { status: 'todo', labels: ['a'], priority: 'high' }, 'claude');
    addComment(db, one.id, 'hello', 'claude');
    addRelation(db, one.id, two.id, 'blocks');
    addRelation(db, one.id, two.id, 'blocks');
    putArtifact(db, one.id, { name: 'a.html', content: '<!doctype html><p>1</p>' });
    putArtifact(db, one.id, { name: 'a.html', content: '<!doctype html><p>2</p>' });
    const before = updateTicket(db, two.id, { rank: 5 });
    const same = updateTicket(db, two.id, { title: 'Two', assignee: '' });
    assert.deepEqual(same, before, 'an edit that changes nothing leaves the ticket alone');
    const live = rows(db);
    replayInto(db, readAllEvents(eventsDir(scopeDir)));
    assert.deepEqual(rows(db), live);
  } finally {
    globalThis.Date = RealDate;
    db.close(); rmSync(root, { recursive: true, force: true });
  }
});
