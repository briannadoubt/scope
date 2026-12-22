import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import test from 'node:test';

const root = process.cwd();
const pluginDir = join(root, 'plugins/scope');

function readJson(path) {
  return JSON.parse(readFileSync(path, 'utf8'));
}

test('Codex plugin ships a comprehensive manifest and app surfaces', () => {
  const manifest = readJson(join(pluginDir, '.codex-plugin/plugin.json'));

  assert.equal(manifest.name, 'scope');
  assert.equal(manifest.skills, './skills/');
  assert.equal(manifest.apps, './.app.json');
  assert.equal(manifest.interface.displayName, 'Scope');
  assert.match(manifest.interface.longDescription, /sidebar/i);
  assert.ok(manifest.interface.composerIcon);
  assert.ok(existsSync(join(pluginDir, manifest.interface.composerIcon)));

  const appConfig = readJson(join(pluginDir, '.app.json'));
  assert.ok(appConfig.apps.scope);
  assert.equal(appConfig.apps.scope.id, 'local.scope.kanban');
  assert.equal(appConfig.apps.scope.category, 'Developer tools');

});

test('Claude and Codex plugins both reach local and online boards', () => {
  const claude = readJson(join(pluginDir, '.claude-plugin/plugin.json'));
  const codex = readJson(join(pluginDir, '.codex-plugin/plugin.json'));
  assert.equal(claude.name, codex.name);
  assert.equal(claude.version, codex.version, 'both hosts ship the same release');
  // Claude always reads .mcp.json. Codex reads the file its manifest names.
  const servers = {
    claude: readJson(join(pluginDir, '.mcp.json')).mcpServers,
    codex: readJson(join(pluginDir, codex.mcpServers)).mcpServers,
  };
  for (const config of Object.values(servers)) {
    assert.equal(config.scope.command, 'scope');
    assert.deepEqual(config.scope.args, ['mcp']);
    assert.match(config['scope-online'].url, /https:\/\/scope-hub\.fly\.dev.*\/mcp$/);
  }
  assert.equal(servers.claude['scope-online'].type, 'http');

  for (const [path, source] of [['.claude-plugin/marketplace.json', (p) => p.source], ['.agents/plugins/marketplace.json', (p) => p.source.path]]) {
    const [plugin] = readJson(join(root, path)).plugins;
    assert.equal(plugin.name, 'scope');
    assert.ok(existsSync(join(root, source(plugin))));
  }
});

test('Codex plugin includes workflow skills and references', () => {
  const expectedSkills = [
    'scope',
    'plan-work',
    'ticket-ops',
    'board-context',
    'git-handoff',
    'multi-agent',
  ];

  for (const name of expectedSkills) {
    const skillPath = join(pluginDir, 'skills', name, 'SKILL.md');
    assert.equal(existsSync(skillPath), true, `${name} skill is missing`);
    const skill = readFileSync(skillPath, 'utf8');
    assert.match(skill, /^---\nname:/);
    assert.match(skill, /scope --json|scope batch|Scope/);
  }

  for (const reference of ['guardrails.md', 'cli-recipes.md', 'ui-surfaces.md']) {
    assert.equal(existsSync(join(pluginDir, 'references', reference)), true);
  }
});

test('npm package includes the Codex plugin bundle', () => {
  const pkg = readJson(join(root, 'package.json'));

  for (const path of ['plugins', '.claude-plugin', '.agents']) assert.ok(pkg.files.includes(path), path);
});
