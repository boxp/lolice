# BOXP-1026: 踏み台と専用 cloudflared を複数ノードに分散し Ansible の接続を守る

仕様: vault `Projects/lolice-bastion-ha/spec.md`

## 背景

BOXP-920 で golyat-3 を drain した際、Ansible の経路（Cloudflare Access → bastion-cloudflared → Service bastion → sshd）の bastion Pod が同じノードに居て退避され、Ansible の SSH が切れた。BOXP-980 で bastion と bastion-cloudflared は別 Deployment に分離済みだが、どちらも 1 Pod だった。

## 変更（この PR）

1. `Deployment/bastion` と `Deployment/bastion-cloudflared` を各 2 Pod にする。
2. 同じ Deployment の Pod を別ノードに置く必須の podAntiAffinity（`kubernetes.io/hostname`）。
   - node affinity で特定ノードに固定する案は採らない（固定先ノードの作業でまた巻き込まれる）。preferred（努力目標）は同居し得るので採らない。
   - ノード余力（2026-12-04 の CPU requests）: golyat-1 93%・golyat-2 55%・golyat-3 24%・golyat-4 99%。追加分は bastion 50m・cloudflared 60m（各 1 Pod 分）で golyat-1〜3 に入る。
3. 更新は maxSurge 1 / maxUnavailable 0（新 Pod が Ready になってから旧 Pod を消す）。
   - maxSurge 0 / maxUnavailable 1 は不採用: 旧 Pod A・新 Pod B が Ready の瞬間に Deployment が A を消し、同時点の PDB（Ready 2）で drain が B を退避でき、Deployment の直接削除は PDB を消費しないため 0 Pod になり得る（codex review P0）。
   - maxUnavailable 0 なら Deployment 側は Ready 3 のときだけ 1 つ消すので、1 ノードの drain と重なっても 1 Pod 以上残る。2 ノード同時 drain はしない運用（BOXP-920/269 は 1 台ずつ）。
   - surge Pod は 3 台目のノードが要る（追加 50m/60m、golyat-1〜3 のどれかに入る）。入らなければ Pending で更新が止まるだけで、旧 2 Pod は残る。
4. PodDisruptionBudget minAvailable 1（drain は 1 Pod ずつ、もう 1 Pod が Ready でないと待つ）。minAvailable 2 は通常時 drain が永久に止まるので採らない。
5. sshd のホスト鍵を 2 Pod で共有する。ESO SSHKey generator（rsa 3072 / ecdsa 256 / ed25519）＋ ExternalSecret `refreshPolicy: CreatedOnce` で 1 度だけ生成した Secret を `/etc/ssh/keys` に読み取り専用で載せる。
   - 理由: 接続ごとにどちらの Pod に入るか決まらず、Pod ごとに鍵が違うと同じ job の 2 本目の接続で known_hosts が不一致になる（accept-new も変わった鍵は拒否）。
6. conftest policy `policy/kubernetes/bastion_ha.rego` で 1〜3・5 の後戻りを CI で止める。

変えないもの: トンネル（ID・token・ホスト名・origin）、Cloudflare Access、authorized_keys、NetworkPolicy、他の cloudflared。

## 確認済み（PR 前）

- panubo/sshd:1.5.0 に読み取り専用・0400・symlink（Secret volume と同じ形）で 3 鍵を置くと `Found host keys in keys directory` で起動し、ssh-keyscan の提示鍵が載せた鍵と一致、ansible でログインできる（docker でローカル確認）。
- ESO v2.15.0 の SSHKey generator は OpenSSH 形式の `privateKey` を出す（`ssh.MarshalPrivateKey`）。クラスタに CRD あり。
- policy は現行 main のマニフェストで 7 件失敗、変更後に 0 件。`scripts/static-manifest-check.sh` 合格。

## 配備の順序（安全な順）

1. BOXP-980 の段階2 安定観察（13:30 UTC 予定）・BOXP-1014 の bastion token 交換・BOXP-920/269 のノード作業と同時に入れない。
2. merge 前に Ansible 系 workflow（apply-ansible / upgrade-k8s / worker-hwe-kernel）が走っておらず、Loki の sshd ログイン・tunnel 同時接続が 0 であることを確認する（bastion Pod の入れ替えで使用中セッションは切れる）。
3. 同期後: Secret 3 件生成 → bastion 2 Pod が別ノードで Ready・同じホスト鍵 → bastion-cloudflared 2 Pod が別ノードで Ready・connector 登録。
4. 通常の Cloudflare Access 経由の SSH/Ansible（例: apply-ansible の check や worker-hwe-kernel mode=check）と、Pod 1 つ削除後の再接続を確認する。検証のためだけのノード停止はしない。

## 対象ノード退避前の事前確認（次段）

drain 対象ノード N 上に bastion / bastion-cloudflared Pod があれば、cordon → 該当 Pod を evict → 別ノードで Ready → 再接続 → N 上 0 を再確認してから drain に入る。arch の worker-hwe-kernel / upgrade-k8s への組み込みは別 PR で扱う。

## 戻し方

この PR を revert する（replicas 1・Pod ごとの鍵自動生成に戻る。Secret は ExternalSecret 削除で消える）。

## Lean / TLA+

使わない: 1 つのマニフェストに対する単純な判定と Kubernetes 既存の配置・PDB の動きに任せる構成で、独自の状態機械や並行の規則を実装しないため。
