// Separate synthetic capture process. Only a public pin and socket path.
import { consumeOnce } from '../../../scripts/incident/langfuse-once.mjs';
import { localPatch } from '../../../scripts/incident/langfuse-local.mjs';

const pin = JSON.parse(process.argv[2]);
await consumeOnce(pin, localPatch({ path: 'permit.sock', deadline: 2000 }), 'capture');
