// api-race.sh owns an outer network with the synthetic API and five aliases.
// Replace this process in place, preserving the supervisor's group and stdin.
// Only the isolated restore worker will read the archive.
import { fileURLToPath } from 'node:url';

const child = fileURLToPath(new URL('../../../scripts/incident/langfuse-restore-child.mjs', import.meta.url));
const unshare = '/usr/bin/unshare';
process.execve(unshare, [unshare, '-n', '/usr/bin/python3', '-c', `
import fcntl, os, socket, struct, sys
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
    fcntl.ioctl(sock, 0x8914, struct.pack("16sH14x", b"lo", 0x49))
os.execv(sys.argv[1], sys.argv[1:])
`, process.execPath, child, ...process.argv.slice(2)], process.env);
