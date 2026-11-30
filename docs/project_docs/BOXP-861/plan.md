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
