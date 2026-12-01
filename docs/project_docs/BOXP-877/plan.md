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
