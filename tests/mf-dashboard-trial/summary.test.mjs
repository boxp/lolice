// BOXP-861: 期待値は vault の現行仕様 Projects/mf-dashboard-trial/spec.md 3 章の具体例から書いた。
// 実装（argoproj/mf-dashboard-trial/manifests/scripts/mf-trial.mjs）を読んで写していない。
// 実行: node --test tests/mf-dashboard-trial/  (node:sqlite が要るので Node 22.13 以上)
import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, writeFileSync, rmSync, statSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DatabaseSync } from "node:sqlite";
import { classify, readSummary } from "../../argoproj/mf-dashboard-trial/manifests/scripts/mf-trial.mjs";

const NOW = new Date("2026-11-30T12:00:00Z");
const MAX = 36;

// --- classify: 仕様 3 章の表を 1 行ずつ ---
const value = (updatedAt) => ({ totalAssetsJpy: 5700000, asOfDate: "2026-11-30", updatedAt });

test("DB なし → missing / null / no-database", () => {
  const r = classify({ db: { kind: "absent" }, lastAttempt: null, now: NOW, maxAgeHours: MAX });
  assert.equal(r.state, "missing");
  assert.equal(r.totalAssetsJpy, null);
  assert.deepEqual(r.reasons, ["no-database"]);
});

test("壊れた DB → missing / unreadable-database", () => {
  const r = classify({ db: { kind: "unreadable" }, lastAttempt: { at: "2026-11-30T11:00:00Z", result: "ok" }, now: NOW, maxAgeHours: MAX });
  assert.equal(r.state, "missing");
  assert.equal(r.totalAssetsJpy, null);
  assert.deepEqual(r.reasons, ["unreadable-database"]);
});

test("資産推移 0 行 → missing / no-asset-history", () => {
  const r = classify({ db: { kind: "empty", updatedAt: "2026-11-30T11:00:00Z" }, lastAttempt: { at: "2026-11-30T11:00:00Z", result: "ok" }, now: NOW, maxAgeHours: MAX });
  assert.equal(r.state, "missing");
  assert.equal(r.totalAssetsJpy, null);
  assert.deepEqual(r.reasons, ["no-asset-history"]);
});

test("新しい値・成功 → fresh / ageHours 1", () => {
  const r = classify({ db: { kind: "value", ...value("2026-11-30T11:00:00Z") }, lastAttempt: { at: "2026-11-30T11:00:00Z", result: "ok" }, now: NOW, maxAgeHours: MAX });
  assert.equal(r.state, "fresh");
  assert.equal(r.totalAssetsJpy, 5700000);
  assert.equal(r.ageHours, 1);
  assert.deepEqual(r.reasons, []);
});

test("値の後の失敗 → stale / 古い値を残す / last-attempt-failed", () => {
  const r = classify({ db: { kind: "value", ...value("2026-11-30T11:00:00Z") }, lastAttempt: { at: "2026-11-30T11:30:00Z", result: "failed" }, now: NOW, maxAgeHours: MAX });
  assert.equal(r.state, "stale");
  assert.equal(r.totalAssetsJpy, 5700000);
  assert.deepEqual(r.reasons, ["last-attempt-failed"]);
});

test("値より前の古い失敗 → fresh", () => {
  const r = classify({ db: { kind: "value", ...value("2026-11-30T11:00:00Z") }, lastAttempt: { at: "2026-11-30T10:00:00Z", result: "failed" }, now: NOW, maxAgeHours: MAX });
  assert.equal(r.state, "fresh");
});

test("49 時間前 → stale / older-than-max-age", () => {
  const r = classify({ db: { kind: "value", ...value("2026-11-28T11:00:00Z") }, lastAttempt: { at: "2026-11-28T11:00:00Z", result: "ok" }, now: NOW, maxAgeHours: MAX });
  assert.equal(r.state, "stale");
  assert.equal(r.ageHours, 49);
  assert.deepEqual(r.reasons, ["older-than-max-age"]);
});

test("古い値 + その後の失敗 → stale / 両方の理由", () => {
  const r = classify({ db: { kind: "value", ...value("2026-11-28T11:00:00Z") }, lastAttempt: { at: "2026-11-30T06:00:00Z", result: "failed" }, now: NOW, maxAgeHours: MAX });
  assert.equal(r.state, "stale");
  assert.deepEqual(r.reasons, ["older-than-max-age", "last-attempt-failed"]);
});

test("5 分を超えて未来 → stale / updated-at-in-future", () => {
  const r = classify({ db: { kind: "value", ...value("2026-11-30T12:10:00Z") }, lastAttempt: { at: "2026-11-30T12:10:00Z", result: "ok" }, now: NOW, maxAgeHours: MAX });
  assert.equal(r.state, "stale");
  assert.deepEqual(r.reasons, ["updated-at-in-future"]);
});

test("updatedAt なし → stale / no-updated-at", () => {
  const r = classify({ db: { kind: "value", ...value(null) }, lastAttempt: { at: "2026-11-30T11:00:00Z", result: "ok" }, now: NOW, maxAgeHours: MAX });
  assert.equal(r.state, "stale");
  assert.equal(r.ageHours, null);
  assert.deepEqual(r.reasons, ["no-updated-at"]);
});

// --- readSummary: 実際の SQLite と status ファイルから（上流 schema の必要な列だけを再現） ---
function makeDb(path, { scrapedAt = "2026-11-30T11:00:00Z", rows = [["2026-11-29", 5600000], ["2026-11-30", 5700000]], current = true } = {}) {
  const db = new DatabaseSync(path);
  db.exec(`CREATE TABLE groups (id TEXT PRIMARY KEY, name TEXT NOT NULL, is_current INTEGER DEFAULT 0, last_scraped_at TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL);
           CREATE TABLE asset_history (id INTEGER PRIMARY KEY AUTOINCREMENT, group_id TEXT NOT NULL, date TEXT NOT NULL, total_assets INTEGER NOT NULL, change INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL, updated_at TEXT NOT NULL);
           CREATE TABLE accounts (id INTEGER PRIMARY KEY, name TEXT NOT NULL);`);
  db.prepare("INSERT INTO groups VALUES ('g1','現在',?,?, 'x','x')").run(current ? 1 : 0, scrapedAt);
  db.prepare("INSERT INTO groups VALUES ('g2','別',0,?, 'x','x')").run(scrapedAt);
  for (const [d, v] of rows) db.prepare("INSERT INTO asset_history (group_id,date,total_assets,created_at,updated_at) VALUES ('g1',?,?,'x','x')").run(d, v);
  db.prepare("INSERT INTO asset_history (group_id,date,total_assets,created_at,updated_at) VALUES ('g2','2026-12-31',999,'x','x')").run();
  db.prepare("INSERT INTO accounts VALUES (1, 'ひみつ銀行')").run();
  db.close();
}

function withDir(fn) {
  const dir = mkdtempSync(join(tmpdir(), "mf-trial-test-"));
  try { return fn(dir); } finally { rmSync(dir, { recursive: true, force: true }); }
}

test("readSummary: 現在のグループの最新日付の合計だけを返し、口座名を含めない", () => withDir((dir) => {
  makeDb(join(dir, "moneyforward.db"));
  writeFileSync(join(dir, "ingest-status.json"), JSON.stringify({ lastAttemptAt: "2026-11-30T11:00:00Z", lastAttemptResult: "ok", lastSuccessAt: "2026-11-30T11:00:00Z" }));
  const r = readSummary({ dataDir: dir, now: NOW, maxAgeHours: MAX, source: "synthetic" });
  assert.equal(r.state, "fresh");
  assert.equal(r.totalAssetsJpy, 5700000);
  assert.equal(r.asOfDate, "2026-11-30");
  assert.equal(r.updatedAt, "2026-11-30T11:00:00Z");
  assert.equal(r.source, "synthetic");
  assert.deepEqual(r.lastAttempt, { at: "2026-11-30T11:00:00Z", result: "ok" });
  assert.deepEqual(Object.keys(r).sort(), ["ageHours", "asOfDate", "lastAttempt", "reasons", "source", "state", "totalAssetsJpy", "updatedAt"]);
  assert.ok(!JSON.stringify(r).includes("ひみつ銀行"));
}));

test("readSummary: DB なし・status なし → missing", () => withDir((dir) => {
  const r = readSummary({ dataDir: dir, now: NOW, maxAgeHours: MAX, source: "synthetic" });
  assert.equal(r.state, "missing");
  assert.equal(r.totalAssetsJpy, null);
  assert.deepEqual(r.reasons, ["no-database"]);
  assert.equal(r.lastAttempt, null);
}));

test("readSummary: 壊れた DB → missing / unreadable-database", () => withDir((dir) => {
  writeFileSync(join(dir, "moneyforward.db"), "this is not sqlite");
  const r = readSummary({ dataDir: dir, now: NOW, maxAgeHours: MAX, source: "synthetic" });
  assert.equal(r.state, "missing");
  assert.deepEqual(r.reasons, ["unreadable-database"]);
}));

test("readSummary: 現在のグループがない → missing / no-asset-history", () => withDir((dir) => {
  makeDb(join(dir, "moneyforward.db"), { current: false });
  const r = readSummary({ dataDir: dir, now: NOW, maxAgeHours: MAX, source: "synthetic" });
  assert.equal(r.state, "missing");
  assert.deepEqual(r.reasons, ["no-asset-history"]);
}));

test("readSummary: 失敗の記録 → stale で古い値", () => withDir((dir) => {
  makeDb(join(dir, "moneyforward.db"));
  writeFileSync(join(dir, "ingest-status.json"), JSON.stringify({ lastAttemptAt: "2026-11-30T11:30:00Z", lastAttemptResult: "failed", lastSuccessAt: "2026-11-30T11:00:00Z" }));
  const r = readSummary({ dataDir: dir, now: NOW, maxAgeHours: MAX, source: "synthetic" });
  assert.equal(r.state, "stale");
  assert.equal(r.totalAssetsJpy, 5700000);
  assert.deepEqual(r.reasons, ["last-attempt-failed"]);
}));

test("readSummary: 読んでも DB を書き換えない（読み取り専用で開く）", () => withDir((dir) => {
  const p = join(dir, "moneyforward.db");
  makeDb(p);
  const { mtimeMs } = statSync(p);
  readSummary({ dataDir: dir, now: NOW, maxAgeHours: MAX, source: "synthetic" });
  assert.equal(statSync(p).mtimeMs, mtimeMs);
}));
