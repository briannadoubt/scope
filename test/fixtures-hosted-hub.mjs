// A hosted hub in its own process, for tests that need two hubs sharing one
// database. Prints its URL, then runs until stdin closes.
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const root = mkdtempSync(join(tmpdir(), 'scope-hub-proc-'));
process.env.HOME = root;
process.env.SCOPE_TENANT_DIR = join(root, 'tenants');
const { WorkspaceManager } = await import('../src/workspaces.js');
const { startServer } = await import('../src/server.js');
const server = await startServer({
  workspaces: new WorkspaceManager(), port: 0, silent: true, discoverable: false, tls: false, cloud: true,
});
process.stdout.write(`http://127.0.0.1:${server.address().port}\n`);
process.stdin.resume();
process.stdin.on('end', () => { rmSync(root, { recursive: true, force: true }); process.exit(0); });
