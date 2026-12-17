import { isolated } from './langfuse-isolated.mjs';
await isolated(process.cwd(), '/tools/minio', '/app/worker/', true);
