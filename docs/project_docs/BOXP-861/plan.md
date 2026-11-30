# BOXP-861: lolice で mf-dashboard（マネーフォワード ME 資産同期）を合成データで試す

現行仕様: Obsidian vault `Projects/mf-dashboard-trial/spec.md`（この plan は票ごとの記録）。

## 目的と範囲

- 上流 [hiroppy/mf-dashboard](https://github.com/hiroppy/mf-dashboard)（MIT）の「取得 → SQLite 保存 → 読み取り専用参照」を、lolice の隔離 namespace `mf-dashboard-trial` で **合成データだけ** で動かす。
- コハコ向けに返すのは総資産の合計・更新日時・鮮度（`fresh` / `stale` / `missing`）だけ。
- 範囲外: 実アカウントでのログイン・取得・更新、認証情報の配置、Hermes からの接続、web UI、公開入口、恒久運用、追加課金。

## 上流の固定版と使う部分

| 項目 | 値 |
|---|---|
| commit | `9139ebcecf7cbee219ffcce1380078aadbcfd07c`（2026-11-30 時点の main。最新 tag v2.2.0 は 216 commit 前） |
| tarball sha256 | `85d624aa54564ec18458493e15a7bc0647b5200e53602bafaef67299a6a155ad`（codeload） |
| 使う部分 | `packages/db`（drizzle migration と合成データ seed `src/seed.ts`）と `tsx`。`pnpm install --frozen-lockfile --ignore-scripts` |
| 使わない部分 | `apps/crawler`（Playwright・1Password・ME へのログイン）、`apps/web`、`apps/mcp`、cloudflared、通知（Slack / Discord）、LLM によるカテゴリ推論 |

## 構成

- `prepare`（init）: tarball を取得 → sha256 照合 → 展開 → 依存を入れる。
- `ingest`: 上流 seed で staging DB を作り、検査（integrity・現在のグループ・資産推移）して `last_scraped_at` を取り込み時刻にしてから rename で差し替える。失敗時は本番 DB を触らず status に `failed` を書く。seed の出力は `/work` にだけ置き、標準出力（Loki）へ出さない。
- `summary`: `node:sqlite` で DB を読み取り専用で開き、`GET /v1/summary` だけを返す。
- データは emptyDir だけ（Longhorn は S3 へ日次 backup されるため使わない）。
- AppProject は ConfigMap / Service / Deployment / Calico NetworkPolicy だけ。Secret・PVC・Ingress・RBAC は不可。
- NetworkPolicy: summary へは同じ namespace の検証用 reader だけ。外へは DNS とクラスタ外の 443 だけ。

## 境界の確認項目（受入条件との対応）

| 受入条件 | 確認方法 |
|---|---|
| lolice 上で起動・取り込み | Argo 同期後、pod Ready と `summary` の `fresh` |
| 集計の読み取り | reader pod から Service 経由で `GET /v1/summary` |
| 失敗時に古い値と欠測を区別 | `ingest.sh once --simulate-failure` → `stale` + 旧値 + `last-attempt-failed`、DB 削除相当（再起動直後）→ `missing` + `null` |
| 汎用 runner から届かない | codex-workspace から Service へ接続して届かないこと |
| ログへ金額を出さない | `kubectl logs` に金額・口座名がないこと |
| 撤去方法 | vault 仕様 4 章 |

## ME 利用規約（https://moneyforward.com/terms 、2024-11-01 最終改定）

- 第11条2項: ID・パスワードを第三者に利用させてはならない。
- 第11条4項: 本サービスによる各金融機関への自動入力・自動接続は利用者の責任。
- 第13条(43): 「正式には公開されていない操作方法、及び本サービス利用契約において定められた方法以外の方法によって本サイト又は本アプリのサービスを利用する行為」を禁止。

上流 crawler はブラウザ自動操作で ME にログインするため、第13条(43) に当たる可能性がある。実アカウント試験は、この点を Owner が判断し、本人が自分で認証情報を置く手順（チャットに出さない）を用意してから案内する。

## 検証の強さ

- Lean は使わない: 判定は入力 → 出力の関数で、仕様の例から書いた直接テスト（`tests/mf-dashboard-trial/`）で足りる。
- TLA+ は使わない: 書き手は ingest 1 つ。DB → status の順に rename し、読み手は「失敗時刻 ≥ updatedAt のときだけ stale」と比べるので読む順に依らない。実際の同時実行は cluster 上の手動確認だけ。

## 初回配備後の修正（2026-11-30）

- 事象: #1513 配備後、`summary` が起動直後に exit 0 で CrashLoopBackOff、`ingest` も取り込みをせず無出力（Loki には `prepare: ok` だけ）。
- 原因: ConfigMap のファイルは `<dir>/f -> ..data/f` の symlink で mount される。`import.meta.filename`（実体パス）と `process.argv[1]`（symlink パス）が一致せず、main 判定が偽になっていた。手元の docker 検証は symlink のない mount だったため再現しなかった。
- 修正: 実体パス同士（`realpathSync`）で比べる。ConfigMap と同じ symlink 構成で起動するテストを追加。
- 観測: 検証する側（codex-workspace）は `mf-dashboard-trial` で `pods/exec`・`pods/log` を持たないため、exec なしで受入条件を観測できるようにする。
  - reader は 60 秒ごとに summary を取得し、判定だけを 1 行（`reader state=… reasons=… total=present|null ageHours=… lastAttempt=…`）出す。金額・日付は出さない。Loki（Grafana 読み取り）で確認する。
  - ingest は `MF_FAILURE_DRILL_SECONDS=300` のとき、起動ごとに 1 回だけ「起動時の取り込み → 300 秒後に失敗の模擬 → 300 秒後に通常の取り込み」を行う。
- レビュー P2（定期取り込みと手動検証の重なり）: `flock -n` で取り込みを 1 つに限り、後から始めた方は何も触らず `busy` で終わる。
- 確認方法（受入条件との対応の更新）: Loki の reader 行で `missing(no-database)` → `fresh` → `stale(last-attempt-failed, total=present)` → `fresh` の順に並ぶこと、`summary`/`ingest`/`reader` のログに金額がないこと、codex-workspace から `mf-trial-summary:8080` に届かないこと。
- レビュー P1（reader が初回取り込み後に起動すると missing を記録できない）: 失敗訓練の最初に「起動後 300 秒は取り込まない欠測の時間」を置く。reader の間隔 60 秒より十分長く、reader が動いていれば missing を 4 回以上記録する。reader は別 Deployment で mf-trial の再起動では止まらず、prepare（数分）の間に起動済みになる。reader だけ後から起動した場合は mf-trial を rollout し直す。テスト: 起動 1 秒後（N=2）に summary が `missing/no-database` で取り込みがまだないことを確認してから ok → failed → ok を見る。

## 撤去（2026-11-30、Owner 選択 A: 実アカウントで試さない）

vault `Projects/mf-dashboard-trial/spec.md` 4 章の 3 段階で撤去する。codex-workspace SA は Application・AppProject・Namespace を消せないため、Git で消せる中身を先に消す。

1. 段階1（#1517、merge 済み 809af22。13:57:54 prune 完了）: `manifests/kustomization.yaml` を `resources: []` にし、Application に `allowEmpty: true` を足す（無いと自動同期は全資源の prune を拒む）。Application の `prune: true` で Deployment 2・Service・ConfigMap・Calico NP 2 が消える。scripts と tests は段階2 まで残す（CI の test step を壊さないため）。
2. 段階2（この PR）: `argoproj/mf-dashboard-trial/`・`argoproj/kustomization.yaml` の 3 行・`tests/mf-dashboard-trial/`・CI の test step を削除。
3. 段階3（管理者）: Application・AppProject・Namespace `mf-dashboard-trial` を削除。
