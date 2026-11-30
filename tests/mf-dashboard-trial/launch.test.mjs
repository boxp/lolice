// BOXP-861: 起動・取り込みの排他・失敗訓練・reader の 1 行（vault 仕様 Projects/mf-dashboard-trial/spec.md
// 2 章 8〜9、3 章「起動」、7 章）。期待値は仕様の文から書いた。上流の代わりに偽の tsx（合成 DB を作るだけ）を使う。
// 実行: node --test tests/mf-dashboard-trial/  （配備と同じ Node image。flock は image の util-linux）
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawn, spawnSync } from "node:child_process";
import { chmodSync, copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { readerLine } from "../../argoproj/mf-dashboard-trial/manifests/scripts/mf-trial.mjs";

const SCRIPTS = resolve(import.meta.dirname, "../../argoproj/mf-dashboard-trial/manifests/scripts");

// ConfigMap の mount と同じ形: <dir>/..data/<file> が実体、<dir>/<file> はそこへの symlink
function configMapDir() {
  const dir = mkdtempSync(join(tmpdir(), "mf-cm-"));
  mkdirSync(join(dir, "..2026_11_30_00_00_00.000"));
  for (const f of ["mf-trial.mjs", "ingest.sh"]) copyFileSync(join(SCRIPTS, f), join(dir, "..2026_11_30_00_00_00.000", f));
  symlinkSync("..2026_11_30_00_00_00.000", join(dir, "..data"));
  for (const f of ["mf-trial.mjs", "ingest.sh"]) symlinkSync(join("..data", f), join(dir, f));
  return dir;
}

// 上流 seed の代わり: DB_PATH に現在のグループと資産推移 1 行を書く。FAKE_SEED_SLEEP 秒待ってから終わる。
function fakeSrc() {
  const src = mkdtempSync(join(tmpdir(), "mf-src-"));
  mkdirSync(join(src, "packages/db/src"), { recursive: true });
  mkdirSync(join(src, "node_modules/.bin"), { recursive: true });
  const tsx = join(src, "node_modules/.bin/tsx");
  writeFileSync(tsx, `#!/usr/bin/env node
const { DatabaseSync } = require("node:sqlite");
const db = new DatabaseSync(process.env.DB_PATH);
db.exec("CREATE TABLE groups (id TEXT, is_current INTEGER, last_scraped_at TEXT)");
db.exec("CREATE TABLE asset_history (group_id TEXT, date TEXT, total_assets INTEGER)");
db.exec("INSERT INTO groups VALUES ('g', 1, NULL)");
db.exec("INSERT INTO asset_history VALUES ('g', '2026-11-30', 5700000)");
db.close();
const s = Number(process.env.FAKE_SEED_SLEEP || "0");
if (s > 0) Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, s * 1000);
`);
  chmodSync(tsx, 0o755);
  return src;
}

function env(extra) {
  const data = mkdtempSync(join(tmpdir(), "mf-data-"));
  const work = mkdtempSync(join(tmpdir(), "mf-work-"));
  return { ...process.env, MF_DATA_DIR: data, MF_WORK_DIR: work, ...extra };
}

test("symlink 経由で起動しても summary を出す（DB なし → missing）", () => {
  const cm = configMapDir();
  const e = env({});
  const r = spawnSync("node", [join(cm, "mf-trial.mjs"), "summary"], { env: e, encoding: "utf8" });
  assert.equal(r.status, 0);
  const s = JSON.parse(r.stdout);
  assert.equal(s.state, "missing");
  assert.deepEqual(s.reasons, ["no-database"]);
  rmSync(cm, { recursive: true, force: true });
});

test("symlink 経由の取り込みで DB が差し替わり fresh になる", () => {
  const cm = configMapDir();
  const e = env({ MF_SRC_DIR: fakeSrc() });
  const r = spawnSync("sh", [join(cm, "ingest.sh"), "once"], { env: e, encoding: "utf8" });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /ingest result=ok/);
  assert.ok(existsSync(join(e.MF_DATA_DIR, "moneyforward.db")));
  const s = JSON.parse(spawnSync("node", [join(cm, "mf-trial.mjs"), "summary"], { env: e, encoding: "utf8" }).stdout);
  assert.equal(s.state, "fresh");
  assert.equal(s.totalAssetsJpy, 5700000);
});

function run(args, e) {
  return new Promise((res) => {
    const p = spawn("sh", args, { env: e });
    let out = "";
    p.stdout.on("data", (d) => (out += d));
    p.stderr.on("data", (d) => (out += d));
    p.on("close", (code) => res({ code, out }));
  });
}

test("取り込みは同時に 1 つだけ: 後から始めた方は busy で終わり、先の取り込みは成功する", async () => {
  const cm = configMapDir();
  const e = env({ MF_SRC_DIR: fakeSrc(), FAKE_SEED_SLEEP: "2" });
  const first = run([join(cm, "ingest.sh"), "once"], e);
  await new Promise((r) => setTimeout(r, 700));
  const second = await run([join(cm, "ingest.sh"), "once", "--simulate-failure"], e);
  assert.match(second.out, /busy/);
  assert.notEqual(second.code, 0);
  const f = await first;
  assert.equal(f.code, 0, f.out);
  assert.match(f.out, /ingest result=ok/);
  const status = JSON.parse(readFileSync(join(e.MF_DATA_DIR, "ingest-status.json"), "utf8"));
  assert.equal(status.lastAttemptResult, "ok");
});

test("失敗訓練: 起動後 N 秒は欠測 → ok → N 秒後に simulated-failure → さらに N 秒後に ok", async () => {
  const cm = configMapDir();
  const e = env({ MF_SRC_DIR: fakeSrc(), MF_FAILURE_DRILL_SECONDS: "2", MF_INGEST_INTERVAL_SECONDS: "3600" });
  // 子の sleep も止めるためプロセスグループごと kill する
  const p = spawn("sh", [join(cm, "ingest.sh"), "loop"], { env: e, detached: true });
  let out = "";
  p.stdout.on("data", (d) => (out += d));
  p.stderr.on("data", (d) => (out += d));
  try {
    // 欠測の時間（起動後 N 秒）: まだ取り込まず、summary は missing / no-database
    await new Promise((r) => setTimeout(r, 1000));
    const early = spawnSync("node", [join(cm, "mf-trial.mjs"), "summary"], { env: e, encoding: "utf8" });
    const s = JSON.parse(early.stdout);
    assert.equal(s.state, "missing", out);
    assert.deepEqual(s.reasons, ["no-database"]);
    assert.equal(s.totalAssetsJpy, null);
    assert.doesNotMatch(out, /ingest result=/);
    await new Promise((r) => setTimeout(r, 8000));
  } finally {
    process.kill(-p.pid, "SIGKILL");
  }
  const results = [...out.matchAll(/ingest result=(\w+)(?: cause=([\w-]+))?/g)].map((m) => m[2] ? `${m[1]}:${m[2]}` : m[1]);
  assert.deepEqual(results, ["ok", "failed:simulated-failure", "ok"], out);
});

// --- 7 章: reader の 1 行 ---
test("reader 行: missing（起動直後）", () => {
  assert.equal(
    readerLine({ state: "missing", totalAssetsJpy: null, ageHours: null, reasons: ["no-database"], lastAttempt: null }),
    "reader state=missing reasons=no-database total=null ageHours=null lastAttempt=none",
  );
});

test("reader 行: stale（失敗訓練後、旧値あり）。金額は書かない", () => {
  const line = readerLine({
    state: "stale", totalAssetsJpy: 5700000, asOfDate: "2026-11-30", updatedAt: "2026-11-30T11:00:00Z",
    ageHours: 0.1, reasons: ["last-attempt-failed"], lastAttempt: { at: "2026-11-30T11:05:00Z", result: "failed" },
  });
  assert.equal(line, "reader state=stale reasons=last-attempt-failed total=present ageHours=0.1 lastAttempt=failed");
  assert.doesNotMatch(line, /5700000|2026-11-30/);
});

test("reader 行: fresh で reasons が空なら -", () => {
  assert.equal(
    readerLine({ state: "fresh", totalAssetsJpy: 1, ageHours: 0, reasons: [], lastAttempt: { at: "x", result: "ok" } }),
    "reader state=fresh reasons=- total=present ageHours=0 lastAttempt=ok",
  );
});
