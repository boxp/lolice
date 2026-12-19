// Synthetic Pod only. The source and every peer are bound to loopback.
import { syntheticAudit } from './synthetic-audit.mjs';
await syntheticAudit('/app/worker');
