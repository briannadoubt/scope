import { spawnSync } from 'node:child_process';

/** Facts about the git checkout an agent is working in, recorded on claims. */

function git(cwd, args) {
  const result = spawnSync('git', args, { cwd, encoding: 'utf8' });
  return result.status === 0 ? result.stdout : '';
}

export function gitExecutionContext(cwd = process.cwd()) {
  const read = (...args) => git(cwd, args).trim() || null;
  return {
    worktree: read('rev-parse', '--show-toplevel'),
    branch: read('branch', '--show-current'),
    baseSha: read('rev-parse', 'HEAD'),
  };
}

export function gitChangedFiles(cwd = process.cwd()) {
  const list = (...args) => git(cwd, args).split('\0').map((item) => item.trim()).filter(Boolean);
  return Array.from(new Set([
    ...list('diff', '--name-only', '-z', 'HEAD'),
    ...list('ls-files', '--others', '--exclude-standard', '-z'),
  ])).sort();
}
