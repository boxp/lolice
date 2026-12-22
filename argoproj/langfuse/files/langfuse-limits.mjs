// BOXP-1285. One bounded generation, far below the approved 50 GiB. Shared by the
// audit gate, the capture, every hop and the restore, so they cannot disagree.
const MiB = 1024 ** 2;
export const maxObjects = 500;
export const maxBody = 96 * MiB;
export const maxHeader = MiB;
export const maxArchive = 4 + maxHeader + maxBody;
// Restic, bundle and seal overhead for data that does not compress.
export const maxSealed = 104 * MiB;
// Scoped reads: the policy expires after readMs, the client stops earlier.
export const readMs = 60000;
export const abortMs = 55000;
// The four management Pods wait this long for a passing hourly audit.
export const managementMs = 6 * 3600000;
// BOXP-1347: one Drive request's limit, and the publication wait that covers the
// store's 14 serial Drive requests before it publishes (inspect 3, rehearsal 10,
// one cleanup DELETE) with one request to spare.
export const driveRequestMs = 60000;
export const publicWaitMs = 15 * driveRequestMs;
