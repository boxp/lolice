# BOXP-1368: Grok Build 動画の非公開保存先

現行仕様: vault `Projects/grok-video-storage/spec.md`（spec index: grok-video-storage）。

## 範囲

- `argoproj/grok-video-storage`: 動画 1 件への短命署名付き PUT だけを受ける受け口、専用 cloudflared、専用 PVC。
- `argoproj/codex-workspace`: `/etc/grok/managed_config.toml`（Secret から配布）、読取トークン、受け口 8081 への egress 1 本。
- 外部入口（tunnel・DNS・鍵）は boxp/arch `terraform/cloudflare/b0xp.io/grok-video-storage`。先に apply する。
- 共有 MinIO、既存の Access・Role は変えない。

## 検証

- `node --test tests/grok-video-storage/receiver.test.mjs`: 仕様の例、Grok Build 1.0.116 が実際に作った署名、同時 PUT。
- Lean `tests/grok-video-storage/lean/OneShot.lean`: 同じ動画の受理は最大 1 回（列の長さに制限なし）。深さ 3 の全 216 列を実装に流す。
- TLA+ は使わない。同時実行は使用済みの印の排他作成 1 回で決まる。
- 配備後: ダミーの動画で外部入口の拒否と、受け口・cloudflared のログに署名が残らないことを確かめる。

## 運用

- 保管期間: 自動削除なし。合計 4 GiB で受付が止まる。バックアップはない。
- 入口を閉じるとき: cloudflared を 0 台にする。
- 鍵の交換: arch の keepers.rotation を変えて apply する。

## 追補: Opt out でアップロード先を送らせる設定（2026-12-22）

Opt out の本番で、保存先の設定だけでは生成前に「保存先なし」と断られた。模擬 API で比べると、
`tools.disable_zdr_incompatible_tools = true` がない時は CLI がアップロード先を送らず、ある時だけ送る。
この1行を `/etc/grok/managed_config.toml` に足す。環境変数で同じ設定にした実生成は、専用の保存先に届いた。
