/**
 * Reads JSON the way every version of Scope must, so one packet can't mean two things.
 * Ordinary parsers disagree about repeated fields, huge numbers, deep nesting and broken
 * text. `docs/locked-sync-format.md` has the rules, and `LockedJSON.swift` matches this.
 */

const DEPTH = 64;
const BIGGEST = 2 ** 31 - 1;
const NUMBER = /-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?/y;
const PLAIN = /[^"\\\u0000-\u001f]*/y;
const HEX = /[0-9a-fA-F]{4}/y;
const SPACE = /[ \t\r]*/y;
const ESCAPES = { '"': '"', '\\': '\\', '/': '/', b: '\b', f: '\f', n: '\n', r: '\r', t: '\t' };

/** The object in `text`, or null. `loose` also takes spaces, any number (as null) and broken text. */
function read(text, loose) {
  let at = 0;
  const no = () => { throw new SyntaxError('not allowed'); };
  const match = (pattern) => {
    pattern.lastIndex = at;
    const found = pattern.exec(text)?.[0];
    if (found === undefined) no();
    at += found.length;
    return found;
  };
  const space = () => { if (loose) match(SPACE); };
  const next = (character) => { if (text[at] !== character) no(); at += 1; };

  const string = () => {
    next('"');
    let made = '';
    for (;;) {
      made += match(PLAIN);
      if (text[at] === '"') break;
      next('\\');
      const escape = text[at];
      at += 1;
      if (escape === 'u') made += String.fromCharCode(parseInt(match(HEX), 16));
      else made += Object.hasOwn(ESCAPES, escape ?? '') ? ESCAPES[escape] : no();
    }
    at += 1;
    if (!made.isWellFormed()) return loose ? made.toWellFormed() : no();
    return made;
  };

  const value = (depth) => {
    if (depth > DEPTH) no();
    switch (text[at]) {
      case '{': return object(depth);
      case '[': {
        const items = [];
        at += 1;
        space();
        if (text[at] === ']') { at += 1; return items; }
        for (;;) {
          space();
          items.push(value(depth + 1));
          space();
          if (text[at] === ']') { at += 1; return items; }
          next(',');
        }
      }
      case '"': return string();
      case 't': return word('true', true);
      case 'f': return word('false', false);
      case 'n': return word('null', null);
      default: {
        const digits = match(NUMBER);
        if (loose) return null;
        return /^[0-9]{1,10}$/.test(digits) && Number(digits) <= BIGGEST ? Number(digits) : no();
      }
    }
  };
  const word = (text_, meaning) => {
    if (!text.startsWith(text_, at)) no();
    at += text_.length;
    return meaning;
  };
  const object = (depth) => {
    const fields = new Map();
    next('{');
    space();
    if (text[at] === '}') { at += 1; return {}; }
    for (;;) {
      space();
      const name = string();
      if (fields.has(name)) no();
      space();
      next(':');
      space();
      fields.set(name, value(depth + 1));
      space();
      if (text[at] === '}') { at += 1; break; }
      next(',');
    }
    return Object.assign(Object.create(null), Object.fromEntries(fields));
  };

  try {
    space();
    const made = object(1);
    space();
    return at === text.length ? made : null;
  } catch (error) {
    if (error instanceof SyntaxError) return null;
    throw error;
  }
}

/** A packet's first line. */
export const readHeader = (line) => read(line, false);

/** A change's `{ id, kind }`, or null for a line that isn't a change. */
export function readChange(line) {
  const change = read(line, true);
  return typeof change?.id === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(change.id)
    ? { id: change.id, kind: typeof change.kind === 'string' ? change.kind : null } : null;
}
