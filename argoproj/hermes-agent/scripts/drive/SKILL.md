---
name: google-drive
description: "Use when the Owner asks to find, read, create or update files in their Google Drive (My Drive), including uploading or downloading large (multi-GB) files with resume. Goes through drive-broker; no delete, sharing or publishing."
---

# Google Drive（drive-broker 経由）

Owner のマイドライブ全域を **検索・読み取り・作成・更新** できる。Google のトークンはこちらに無く、
`/opt/drive-broker/drive.sh` が Pod の ServiceAccount トークン（audience `drive-broker`）で仲介サービスを呼ぶ。
Gmail・Calendar（google-workspace スキル）とは別の認可。現行仕様: vault `Projects/google-drive-broker/spec.md`。

## 使い方

CLI は PATH に無いので、必ず絶対パス `/opt/drive-broker/drive.sh` で呼ぶ。

- `/opt/drive-broker/drive.sh status` … 連携済みか（`connected`）と最後の同意時刻（`boundAt`）。終了 3 / `not_connected` なら「Owner が https://drive-broker.b0xp.io で Drive の同意をする必要がある」と伝える。
- `/opt/drive-broker/drive.sh search --query 見積` … 全文検索。`--name` 名前の一部、`--parent` フォルダ ID、`--mime`、`--q`（Drive の検索式）、`--limit`（最大 50）、`--page`。ゴミ箱の中は出ない。
- `/opt/drive-broker/drive.sh get ID` … メタデータ（`version` を含む。`version` は最終更新時刻 modifiedTime の文字列）。
- `/opt/drive-broker/drive.sh read ID` … 中身。Google ドキュメントは Markdown、スプレッドシートは CSV（先頭シート）、スライドはテキスト。5 MiB まで。
- `echo '{"name":"メモ","parentId":"フォルダID","content":"本文"}' | /opt/drive-broker/drive.sh create` … 作成（`"convertTo":"document"` で Markdown から Google ドキュメント、`"folder":true` でフォルダ）。
- `echo '{"content":"新しい本文","expectedVersion":"2026-11-29T06:48:15.363Z"}' | /opt/drive-broker/drive.sh update ID` … 中身や名前（`name`）の更新。`expectedVersion` には直前の `get`・`create`・`update` の応答の `version` をそのまま入れる（違えば 409 で書かない）。Google 形式へ中身を書くときの形式: ドキュメントは Markdown（既定）・text/plain・HTML・docx、スプレッドシートは CSV（既定）・xlsx、スライドは pptx だけ（`"mimeType"` と `contentBase64` で渡す。文字列では書けない）。それ以外の Google 形式（図形描画など）の中身は書けない（415 `unsupported_import`、名前の変更はできる）。

## 大きなファイル（数 GB）の送受信

`read` / `create` / `update` は 5 MiB まで。それより大きいファイル（動画・バックアップなど）は次を使う。Drive 上は分割されない 1 つのファイルになる。

- `/opt/drive-broker/drive.sh upload /path/to/file --parent フォルダID [--name 名前] [--mime video/mp4]` … 新しいファイルとして送る（既存ファイルの置き換えはできない）。8 MiB ずつ送り、最後に手元の sha256 と Drive の sha256Checksum を照合して `verified sha256 …` を出す。
- `/opt/drive-broker/drive.sh download FILE_ID /path/to/out` … 途中のものは drive.sh が新しく作る作業ディレクトリ `out.drive-download/` の中だけに置き、照合が合ったら `out` にして作業ディレクトリを片付ける。`out` が既にあれば上書きしない。`out.drive-download` が drive.sh の同じ FILE_ID の途中のものでなければ（ファイル・リンク・info なし・別 ID）触らず終了 2。それ以外の手元のファイル（`out.part` など）には一切触らない。Google 形式（ドキュメント等）は `read` を使う。
- 中断（通信断・Pod の停止・Ctrl-C・終了 5）しても、**同じコマンドをもう一度実行すれば続きから**。broker が再起動していたらアップロードは最初からやり直しになる（Drive に途中のファイルは残らない）。
- 終了 6 は照合の不一致・照合不能。アップロードなら Drive 上にできたファイル（表示される id）を Owner に知らせる（broker からは消せない）。ダウンロードなら手元の途中ファイルは消える。
- 上限: 1 ファイル 50 GiB。Drive の空きから送る大きさを引いて 2 GiB を切るなら 507 `insufficient_storage` で始めない（Gmail と共用の容量を守るため）。同時に持てる未完了のアップロードは 3 件まで。速さは家の回線次第。
- 送る先のフォルダは Owner の指示どおりにし、共有されたフォルダへ置かない（broker は共有を付けないが、親フォルダの共有は引き継ぐ）。

## 守ること

- 作成・更新は Owner の依頼・承認の範囲でだけ行う。既存ファイルを書き換える前に、対象（名前・場所）と変更内容を確かめる。
- 既存ファイルの中身の更新は全体の置き換えになる（Google ドキュメントは Markdown からの再取り込みで書式が落ちうる）。必要なら先に Owner に伝える。
- 削除・ゴミ箱移動・共有・権限変更・公開リンク・移動は **できない**（broker に機能がない）。頼まれたら Owner 自身の操作を案内する。
- 一括での書き換えやループでの更新をしない（broker も 10 分 20 回で 429 を返す）。
- トークンやファイルの中身をログ・vault・Git に不用意に写さない。
