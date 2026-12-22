// The local web UI's server in its own process and home folder. Attaches the
// .scope folders given as arguments, prints its URL, then runs until stdin closes.
import { WorkspaceManager } from '../src/workspaces.js';
import { startServer } from '../src/server.js';

const workspaces = new WorkspaceManager();
for (const dir of process.argv.slice(2)) workspaces.attach(dir);
const server = await startServer({ workspaces, port: Number(process.env.PORT || 0), silent: true, quiet: true, discoverable: false, tls: false, cloud: false });
process.stdout.write(`http://127.0.0.1:${server.address().port}\n`);
process.stdin.resume();
process.stdin.on('end', () => process.exit(0));
