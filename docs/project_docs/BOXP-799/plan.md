# BOXP-799: kohako-home が返事をしない（toolset interlock 不一致）

## 原因
- BOXP-786（PR #1476）で kohako-hikae plugin が有効になり、Hermes の `/v1/toolsets` に `kohako-hikae`（tool: `recall`）が増えた。
- kohako-studio BFF と even-g2-lab BFF は `/v1/toolsets` の enabled 集合と `KOHAKO_HERMES_TOOLSETS` の完全一致を送信前に要求する（BOXP-503 の interlock）。不一致のため `toolsets_open` で `POST /v1/runs` を送らず、2026-11-29 00:34Z 以降の家の発言が Hermes に届いていない。

## 対応
- 両 BFF の `KOHAKO_HERMES_TOOLSETS` に `kohako-hikae` を追加し、本番 `/v1/toolsets` の enabled（14 個）と揃える:
  `browser,code_execution,connections,cronjob,delegation,file,kohako-hikae,memory,session_search,skills,terminal,todo,vision,web`
- interlock は緩めない。kohako-hikae も無効化しない（BOXP-786 を巻き戻さない）。
- `recall` は `kohako-g2-*`（と G2 経由の家のターン）では kohako-g2-context の gate で block される（`_FREE_TOOLS` 等に無く、terminal 以外は `_NO_APPROVAL`）。BOXP-503 / BOXP-332 の方針は変わらない。

## 確認
1. merge → Argo CD 同期 → 両 BFF Pod の env が新しい値であること。
2. 家から 1 回発言し、hermes access log に `POST /v1/runs` と `kohako-web-*` の `response ready`。
3. G2 も run が送られること（`toolsets_open` が出ない）。

## 再発防止
- 新しい toolset を出す plugin を Hermes に入れる PR では、同じ PR で両 BFF の `KOHAKO_HERMES_TOOLSETS` を更新する（BOXP-503 の手順 3 と同じ）。

## Spec-first / Lean
- 設定値の変更のみで新しい振る舞いは無いため、spec 追記・Lean モデルは対象外。
