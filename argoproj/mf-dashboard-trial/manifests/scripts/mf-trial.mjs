// BOXP-861: mf-dashboard 試行の補助。現行仕様: vault Projects/mf-dashboard-trial/spec.md
//
//   node mf-trial.mjs serve                     GET /v1/summary だけを返す読み取り専用 server
//   node mf-trial.mjs summary [--now ISO]       同じ JSON を標準出力へ（検証用）
//   node mf-trial.mjs reader                    検証用: summary を定期取得し判定だけを 1 行ずつ出す
//   node mf-trial.mjs finish-ingest STAGING [--simulate-failure]
//                                               staging DB を検査し、更新時刻を記録して本番へ差し替える
//
// 依存は Node 本体だけ（node:sqlite）。上流のコードは読み込まない。
// 応答とログに口座名・金融機関名・明細・口座ごとの残高を出さない。
import { createServer } from "node:http";
import { existsSync, readFileSync, realpathSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { DatabaseSync } from "node:sqlite";

const FUTURE_SKEW_MS = 5 * 60 * 1000;
const DB_FILE = "moneyforward.db";
const STATUS_FILE = "ingest-status.json";

function parseTime(s) {
  if (typeof s !== "string" || s === "") return null;
  const t = Date.parse(s);
  return Number.isNaN(t) ? null : t;
}

// 仕様 3 章の判定。db は {kind: "absent"|"unreadable"|"empty"|"value", totalAssetsJpy, asOfDate, updatedAt}
export function classify({ db, lastAttempt, now, maxAgeHours }) {
  const base = { totalAssetsJpy: null, asOfDate: null, updatedAt: null, ageHours: null, lastAttempt: lastAttempt ?? null };
  if (db.kind === "absent") return { ...base, state: "missing", reasons: ["no-database"] };
  if (db.kind === "unreadable") return { ...base, state: "missing", reasons: ["unreadable-database"] };
  if (db.kind !== "value") return { ...base, state: "missing", reasons: ["no-asset-history"] };

  const reasons = [];
  const updated = parseTime(db.updatedAt);
  const nowMs = now.getTime();
  let ageHours = null;
  if (updated === null) {
    reasons.push("no-updated-at");
  } else {
    ageHours = Math.round(((nowMs - updated) / 3600000) * 10) / 10;
    if (updated - nowMs > FUTURE_SKEW_MS) reasons.push("updated-at-in-future");
    else if (ageHours > maxAgeHours) reasons.push("older-than-max-age");
  }
  const attemptAt = parseTime(lastAttempt?.at);
  if (lastAttempt?.result === "failed" && attemptAt !== null && (updated === null || attemptAt >= updated)) {
    reasons.push("last-attempt-failed");
  }
  return {
    ...base,
    state: reasons.length === 0 ? "fresh" : "stale",
    totalAssetsJpy: db.totalAssetsJpy,
    asOfDate: db.asOfDate,
    updatedAt: db.updatedAt ?? null,
    ageHours,
    reasons,
  };
}

// 現在のグループ（is_current = 1）の最新日付の資産推移を読む。読み取り専用で開く。
export function readDb(path) {
  if (!existsSync(path)) return { kind: "absent" };
  let db;
  try {
    db = new DatabaseSync(path, { readOnly: true });
    const group = db.prepare("SELECT id, last_scraped_at FROM groups WHERE is_current = 1 LIMIT 1").get();
    if (!group) return { kind: "empty" };
    const row = db
      .prepare("SELECT date, total_assets FROM asset_history WHERE group_id = ? ORDER BY date DESC LIMIT 1")
      .get(group.id);
    if (!row) return { kind: "empty", updatedAt: group.last_scraped_at ?? null };
    return {
      kind: "value",
      totalAssetsJpy: Number(row.total_assets),
      asOfDate: String(row.date),
      updatedAt: group.last_scraped_at ?? null,
    };
  } catch {
    return { kind: "unreadable" };
  } finally {
    try { db?.close(); } catch { /* ignore */ }
  }
}

export function readStatus(path) {
  try {
    const s = JSON.parse(readFileSync(path, "utf8"));
    if (typeof s?.lastAttemptAt !== "string") return null;
    return { at: s.lastAttemptAt, result: s.lastAttemptResult === "ok" ? "ok" : "failed" };
  } catch {
    return null;
  }
}

export function readSummary({ dataDir, now, maxAgeHours, source }) {
  const db = readDb(join(dataDir, DB_FILE));
  const lastAttempt = readStatus(join(dataDir, STATUS_FILE));
  const r = classify({ db, lastAttempt, now, maxAgeHours });
  return {
    state: r.state,
    totalAssetsJpy: r.totalAssetsJpy,
    asOfDate: r.asOfDate,
    updatedAt: r.updatedAt,
    ageHours: r.ageHours,
    reasons: r.reasons,
    lastAttempt: r.lastAttempt,
    source,
  };
}

// --- ingest の後半（仕様 2 章の 2〜6） ---
function writeStatus(dataDir, status) {
  const tmp = join(dataDir, `.${STATUS_FILE}.tmp`);
  writeFileSync(tmp, JSON.stringify(status), { mode: 0o600 });
  renameSync(tmp, join(dataDir, STATUS_FILE));
}

function previousSuccess(dataDir) {
  try {
    return JSON.parse(readFileSync(join(dataDir, STATUS_FILE), "utf8")).lastSuccessAt ?? null;
  } catch {
    return null;
  }
}

export function finishIngest({ dataDir, staging, simulateFailure, now = new Date() }) {
  const at = now.toISOString();
  try {
    if (simulateFailure) throw new Error("simulated-failure");
    if (staging === null) throw new Error("upstream-seed-failed");
    const db = new DatabaseSync(staging);
    try {
      const ok = db.prepare("PRAGMA integrity_check").get();
      if (Object.values(ok)[0] !== "ok") throw new Error("integrity-check-failed");
      const group = db.prepare("SELECT id FROM groups WHERE is_current = 1 LIMIT 1").get();
      if (!group) throw new Error("no-current-group");
      const n = db.prepare("SELECT count(*) AS n FROM asset_history WHERE group_id = ?").get(group.id).n;
      if (Number(n) < 1) throw new Error("no-asset-history");
      // crawler が取得時に行う last_scraped_at の更新を模擬する
      db.prepare("UPDATE groups SET last_scraped_at = ? WHERE id = ?").run(at, group.id);
      db.exec("PRAGMA journal_mode = DELETE");
    } finally {
      db.close();
    }
    renameSync(staging, join(dataDir, DB_FILE));
    writeStatus(dataDir, { lastAttemptAt: at, lastAttemptResult: "ok", lastSuccessAt: at });
    return { result: "ok", at };
  } catch (e) {
    if (staging) for (const suffix of ["", "-wal", "-shm", "-journal"]) rmSync(staging + suffix, { force: true });
    writeStatus(dataDir, { lastAttemptAt: at, lastAttemptResult: "failed", lastSuccessAt: previousSuccess(dataDir) });
    return { result: "failed", at, cause: e instanceof Error ? e.message : "unknown" };
  }
}

// --- reader（仕様 7 章）: 金額・日付は書かず、合計は present / null だけ ---
export function readerLine(s) {
  const reasons = Array.isArray(s.reasons) && s.reasons.length > 0 ? s.reasons.join(",") : "-";
  const total = s.totalAssetsJpy === null || s.totalAssetsJpy === undefined ? "null" : "present";
  const age = typeof s.ageHours === "number" ? String(s.ageHours) : "null";
  const last = s.lastAttempt?.result === "ok" || s.lastAttempt?.result === "failed" ? s.lastAttempt.result : "none";
  return `reader state=${s.state} reasons=${reasons} total=${total} ageHours=${age} lastAttempt=${last}`;
}

async function reader() {
  const url = process.env.MF_SUMMARY_URL ?? "http://mf-trial-summary:8080/v1/summary";
  const intervalMs = Number(process.env.MF_READER_INTERVAL_SECONDS ?? "60") * 1000;
  for (;;) {
    try {
      const res = await fetch(url, { signal: AbortSignal.timeout(10000) });
      if (!res.ok) console.log(`reader error=http-${res.status}`);
      else console.log(readerLine(await res.json()));
    } catch (e) {
      console.log(`reader error=${e?.cause?.code ?? e?.name ?? "unknown"}`);
    }
    await new Promise((r) => setTimeout(r, intervalMs));
  }
}

// --- CLI ---
function config() {
  return {
    dataDir: process.env.MF_DATA_DIR ?? "/data",
    maxAgeHours: Number(process.env.MF_MAX_AGE_HOURS ?? "36"),
    source: process.env.MF_DATA_SOURCE ?? "synthetic",
    port: Number(process.env.MF_SUMMARY_PORT ?? "8080"),
  };
}

function serve() {
  const cfg = config();
  const server = createServer((req, res) => {
    const path = (req.url ?? "").split("?")[0];
    if (path === "/healthz") {
      res.writeHead(200, { "content-type": "text/plain" }).end("ok\n");
      return;
    }
    if (path !== "/v1/summary") {
      res.writeHead(404, { "content-type": "application/json" }).end('{"error":"not-found"}\n');
      return;
    }
    if (req.method !== "GET") {
      res.writeHead(405, { allow: "GET", "content-type": "application/json" }).end('{"error":"method-not-allowed"}\n');
      return;
    }
    const s = readSummary({ ...cfg, now: new Date() });
    // ログには判定だけ。金額・日付は出さない。
    console.log(`summary state=${s.state} reasons=${s.reasons.join(",") || "-"}`);
    res.writeHead(200, { "content-type": "application/json", "cache-control": "no-store" }).end(JSON.stringify(s) + "\n");
  });
  server.listen(cfg.port, "0.0.0.0", () => console.log(`summary listening on ${cfg.port}`));
  const stop = () => server.close(() => process.exit(0));
  process.on("SIGTERM", stop);
  process.on("SIGINT", stop);
}

// ConfigMap の mount は symlink（<dir>/f -> ..data/f）なので実体のパス同士で比べる（仕様 3 章「起動」）
function isMainModule() {
  try {
    return Boolean(process.argv[1]) && realpathSync(process.argv[1]) === realpathSync(import.meta.filename);
  } catch {
    return false;
  }
}
const isMain = isMainModule();
if (isMain) {
  const [cmd, ...rest] = process.argv.slice(2);
  if (cmd === "serve") {
    serve();
  } else if (cmd === "reader") {
    reader();
  } else if (cmd === "summary") {
    const i = rest.indexOf("--now");
    const now = i >= 0 ? new Date(rest[i + 1]) : new Date();
    console.log(JSON.stringify(readSummary({ ...config(), now }), null, 2));
  } else if (cmd === "finish-ingest") {
    const staging = rest[0] && rest[0] !== "--none" ? rest[0] : null;
    const r = finishIngest({ dataDir: config().dataDir, staging, simulateFailure: rest.includes("--simulate-failure") });
    console.log(`ingest result=${r.result}${r.cause ? ` cause=${r.cause}` : ""} at=${r.at}`);
    process.exit(r.result === "ok" ? 0 : 1);
  } else {
    console.error("usage: mf-trial.mjs serve | reader | summary [--now ISO] | finish-ingest STAGING|--none [--simulate-failure]");
    process.exit(2);
  }
}
