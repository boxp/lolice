# BOXP-1420: 本番サイト（portfolio・hitohako・video-rotator）の配信を DORA の対象に入れる

仕様の正本: Obsidian `Projects/lolice-dora-metrics/delivery-spec.md` 9 章（経路ごとの扱いは 8.5）。

- `sites.clj`（新）: boxp/arch の本番の job のログと工程の結果から、attempt ごとの結果（届いた・届く前の失敗・配備後の失敗・取り消し・判定不能）と、配信中の中身が変わったかを決める純粋な関数。差し戻しの成否が読めない実行は、次の実行の `serving version` で解く。
- `delivery_metrics.bb collect`: サイトごとの台帳（`site-<サイト>-*.edn`）へ attempt を足し、結果を `sites.edn` に書く。GitHub は読むだけ。変更の一覧とサイトのファイルの一覧は GitHub API で必要な commit だけ読み、答えを残す。
- `delivery_metrics.bb review`: `sites.edn` から「Kubernetes 外の本番配信（計測済み）」の節を足す。読めないサイトは所見 `sites-unreadable`。
- 中身が変わらない出し直し（依存の更新など）は配備に数えず、件数を別に出す。失敗系の 3 指標は `unmeasured`。
- 切り離し: サイトの収集の失敗は、試遊の値・PR の必須チェック・`review-input.edn` を変えない。
- terraform・ansible・Kubernetes の更新などは、扱いと理由を仕様に書くだけで実装しない。
- 権限・通信経路・定期 job・Cloudflare の鍵は足さない。
- Lean / TLA+: 使わない（記録の並び → 結果の入出力の関数で、収集は lock で 1 つだけ動く）。
- 戻し方: この PR を revert する。台帳は別ファイルなので、残っても既存の値に影響しない。
