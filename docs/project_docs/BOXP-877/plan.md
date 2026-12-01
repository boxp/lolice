# BOXP-877: vault を ooedo の起動に依存せず boxp/obsidian-vault へ定常反映する

## 目的

ooedo の Obsidian Git プラグインが担っていた `boxp/obsidian-vault`（private）への 15 分ごとの反映を、
常時稼働の codex-workspace Pod から行う。Owner 承認: 宛先 boxp/obsidian-vault・案B（ooedo 側の自動 Git を止め、常時稼働側だけが main に書く）・Pod の既存 SSH 鍵。

仕様（現行）: Obsidian vault `Projects/BOXP-877/spec.md`。調査: `Projects/BOXP-877/investigation.md`。

## 段階

1. （この PR）sidecar `obsidian-git-mirror` を **dry-run（commit/push しない）** で配備。fetch と差分件数の計算・状態記録だけを行う。
2. Owner が ooedo の Obsidian Git の自動 commit/push/起動時pull を止めたと確認できたら、別 PR で `OBSIDIAN_GIT_MIRROR_MODE=push` に切り替える（CD-03）。
3. 切替後、無害な確認ノートで反映・Pod 再起動後の継続・競合時の停止と通知を確かめる。

## 安全上の決まり

- 対象は現行 repo に入っていた種類の許可リスト（md png jpg jpeg webp gif mp4 jfif svg wav pdf base）だけ。隠しパス、Obsidian Sync の ignoreFolders、50MB 超は入れない。
- 削除は伝播しない。force push しない。外部の更新と vault が食い違えば停止して通知（障害記録 CLI の auto-open）。
- 状態は home PVC の `~/.obsidian-git-mirror/`（blobless bare clone）。vault 内に `.git` を作らない。

## 切り戻し

この PR を revert して sidecar を消す。repo の履歴は残る。

## 段階2 の記録（2026-12-01）

- 2026-12-01 10:03 UTC、家経由で本人から「ooedo の Obsidian Git プラグインを停止済み」と報告（CD-03 の停止確認）。
- 切替前の確認: origin/main=111b0947（2026-11-24 以降 push なし）、Pod 上の dry-run は changed=2137（追加1792・変更345・削除0）。
  変更先の最上位フォルダはすべて既存 repo にあるもの。鍵・トークン形式の文字列の走査で実秘密の検出なし（仕様書内の例示 2 件のみ）。
- `OBSIDIAN_GIT_MIRROR_MODE` を `push` に変更。

### 段階2 の切り戻し

- `OBSIDIAN_GIT_MIRROR_MODE` を `dry-run` に戻す PR（または sidecar 削除）。
- main に入った commit は force push せず、必要なら `git revert` の commit で戻す。
