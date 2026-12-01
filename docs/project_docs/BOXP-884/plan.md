# BOXP-884: VRChat 実プロジェクトを lolice の Unity へ搬入し取り込みを検証する — 計画

正本の計画は Obsidian vault `Projects/vrchat-avatar-on-lolice/plan.md`（段階 2）。前段（段階 1・1.5）の実測・制約は BOXP-865 の Notes。

## 範囲

- やる: SDK 前提の確認（公開サンプル・ログイン無し）→ staging 原本を残したまま非公開の project PVC へコピー →
  件数・バイト数・全ファイル sha256 の照合 → 取り込み前スナップショット → `manifest.json` から `com.coplaydev.unity-mcp`
  だけ外す（他の依存は当初維持）→ 初回 import → コンパイルエラー・代表 prefab・SDK パネルの確認 → 実測の記録。
  VCC / VPM: 同梱パッケージで取り込めるかと、Linux の公式 VPM CLI で同じ版を復元できるかを分けて確かめる（TD-01）。
- やらない: 購入素材のクラスタ外送信、staging・ホスト PC 原本の改変、AWS/S3 設定や転送、VRChat ログイン・アップロード、
  代理の認証・同意、SDK・依存の無断更新、段階 3（実アバターのビルド）。

## 手順と各段の出口

1. **SDK 前提（この PR）**: `ops/sdk-probe.sh` + `ops/BoxpSdkProbe.cs`。公式 VPM の SDK zip（sha256 固定）と SDK 同梱の
   Robot Avatar だけの確認用プロジェクトで、公式 Unity CLI から (a) batch: コンパイル・SDK の型・シェーダープラグイン・
   noexec でないこと・サンプルのシーン、(b) 画面付き: 未ログインで SDK パネルが開くか、`TryGetBuilder` と
   `Build(GameObject)` が通るか。
   - 出口: パネルが開き、コンパイルエラー 0。Build はログイン無しで通る/通らない（ソース上 `_builder` はパネルの
     `PopulateSdkBuilders` で入り、Build 自体はログインを見ないので通る見込み。Builder タブの表示だけがログイン前提）。
   - 止まる: パネルが SDK 改変なしに開かない → 計画 §6 段階 1.5 の中止条件として Owner に報告。
2. **搬入**: 受け取り口 `ops/intake.sh`（本体コンテナの ops、TCP 6090 で 1 接続だけ）と一時 NetworkPolicy
   （codex-workspace からだけ）を git で足し、runner が `scripts/vrchat-unity/intake-send.sh` で staging を非圧縮 tar で流す。
   受け手が件数・バイト数・sha256 一覧のハッシュ・名前を送り手の値と照合し、一致したときだけ `/work/projects/<name>` に置く。
   仕様は vault `Projects/vrchat-avatar-on-lolice/intake-spec.md`、試験 `tests/vrchat-unity/intake-test.sh`。
   - 出口: `result: ok`（31935 files / 6,881,521,875 bytes と一致）。終わったら id を none に戻し一時ルールを消す PR。
3. **取り込み前スナップショット**: project PVC の Longhorn スナップショット（クラスタ内のみ。バックアップ先へは出さない）。
4. **取り込み**: コピー上の `manifest.json` から unity-mcp を外し（差分を記録）、sdk-probe と同じ仕組みで
   batch import → コンパイルエラー一覧 → 代表 prefab と SDK パネル（画面付き）。所要時間・メモリのピーク・Library の大きさを記録。

## 判断の記録

- Lean / TLA+: 使わない。マニフェストと固定手順のスクリプトで、外部（Unity・SDK）の応答で流れが決まり、
  小さな状態機械として述べられる規則は「同じ id は再実行しない・中断は interrupted と記録」だけで、既存の
  owner-build と同じ（手元で再実行・中断を確かめる）。並行実行は supervisord の 1 回起動で起きない。
- 公式 VPM CLI（vrchat.vpm.cli 0.1.28、.NET 8、Linux）で実プロジェクトの `vpm-manifest.json`（版の一覧だけ）から
  11 パッケージを同じ版で復元できることを使い捨てコンテナで確認済み（BOXP-884 Notes）。
