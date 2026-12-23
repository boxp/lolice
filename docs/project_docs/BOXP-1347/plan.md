# BOXP-1347: Langfuse MinIO の Drive 転送失敗の調査と再挑戦の準備（BOXP-1285 後続）

## 既存証跡から分かったこと（2026-12-21 UTC）

- 実退避1回（BOXP-1285, 03:17 UTC の定時監査）は、保存役が 03:18:31 に保存許可を使ったあと、`sealed` 行を出さずに失敗した。取得側の `capture=failed stage=transfer` は 03:18:33。許可を使ってから2秒以内（Loki、namespace langfuse / codex-drive-backup、03:16〜03:28 UTC）。
- 保存処理 `storeDirect` はすべての失敗を固定文言 `transfer rejected` にしていたため、どの段階で失敗したかは記録から分からない。
- Prometheus にはこの Pod のネットワーク送受信の系列がない（cadvisor network 系列がクラスタに無い）。保存役の CPU は 03:19 時点で約 0.008 core（1分で約0.5 CPU秒）。データが小さかったことを示すだけ。
- 書込み経路は実 Google API で一度も通していない（予行は読取の確認だけ）。模擬 Drive と実 API の差が主な候補。

## 主な仮説

1. **最有力**: 作成直後の `files.get` で `sha256Checksum` がまだ無いか、値が違った。保存処理はこれを必須にしていた。Google Drive は作成・更新直後のファイルに SHA-1/SHA-256 をまだ持たないことがある（rclone commit 9b650d35 の記録。rclone の文書も SHA-1/SHA-256 が欠けるファイルがあると書いている）。MD5 はバイナリ内容のファイルにすべて付く。この場合だけ、本人の Drive に暗号文のみの `BOXP-1285.bin` が1件残る。
2. 開始応答（resumable）の Location の形が想定と違った。
3. 許可していない HTTP 状態が返った（送信部が中身を見ずに失敗にする）。

記録が固定文言だけなので、どれが原因かはこの PR でも確定できない。1 は模擬データで再現した（現行コードで保存失敗、修正後は成功）。

## この PR の変更（模擬データだけで試験。実データ・実 Drive は使わない）

- 作成後の属性検査: id・名前・大きさ・`shared: false`・`trashed: false` に加え、`md5Checksum` が手元の値と一致することを必須にする。`sha256Checksum` は、あれば一致を必須、無ければ問わない。SHA-256 の全量照合は、従来どおり読戻しで必ず行う。
- 失敗の記録: 文言は変えず、固定の段階名（token / root / quota / start / session / chunk / complete / meta / readback / input）と HTTP 状態番号（無ければ none）だけを付ける。保存役は `boxp-1285 store failed at=<段階> status=<番号|none>` を1行だけ出す。本文・ヘッダ・ID・URL・資格・例外文は出さない。
- 再送・待ってからの再取得・失敗時の作成済みファイル削除は入れない（削除は Drive への新しい操作なので本人判断事項）。

仕様: Obsidian `Projects/kube-vip-control-plane-vip/langfuse-minio-preflight.md` の「BOXP-1347 保存後の検査と失敗段階の記録」。

Lean・TLA+: 使わない。外部応答で決まる直列の入出力判定で、順序の規則を持たないため、直接試験で確かめる。

## 試験

```
node --test --test-concurrency=1 tests/chainsaw/langfuse/{direct,oauth,drive-http}.test.mjs
node --test --test-concurrency=1 tests/chainsaw/langfuse/*.test.mjs   # 209件: 成功201・失敗0・skip8（restic/MinIO 実体が要るものは Chainsaw CI で実行）
bb tests/chainsaw/langfuse/run-config.bb
bb tests/chainsaw/langfuse/manager-probe.bb
```

追加した試験4件は、修正前のコードでは失敗することを確かめた。

## 再挑戦の前提（この PR の範囲外。満たすまで実データの取得・保存はしない）

1. BOXP-1285 の `BOXP-1285.bin` が残っているかどうかと、その削除について、本人が回答する（エージェントは本人の Drive を探さない・消さない）。
2. 一時構成（管理4役・保存許可・取得パッチ・Calico・Drive 資格の投影）は BOXP-1285 の許可が使用済みで撤去済み。再挑戦には、内容を具体的にまとめて本人の新しい承認が要る。
3. 承認後に予行（模擬データ）を通してから、実退避は最大1回。失敗しても再試行しない。

## 再挑戦: 一時構成の再作成と実Drive書込み予行（CD-02 承認、2026-12-21 UTC）

本人回答: `BOXP-1285.bin` は Drive に残っていない。承認範囲は #2085 相当の一時構成（管理4役 Pod、SA2・Role3・RoleBinding3 の名前限定7操作、保存・取得の印各1回、次の定時監査1回の取得パッチ、役間限定 Calico 5件、Drive 資格は保存役だけ、終了後撤去）と、同じ Drive 保存先での合成ファイル1件の書込み・検査・そのファイルだけの削除の予行1回。

### この PR（prepare・service）

- `docs/project_docs/BOXP-1285/run.json` を #2067 と同じ `prepare`・`service`・固定宛先 `172.217.112.4` に戻し、`run-config.bb --write` で両 namespace の `boxp-1285.yaml` を生成し直した。名前・権限・通信制限・投影は #2067 と同一。旧印（UID bb72e96b / 6d20e186）は撤去済みで、新しく作られる印の UID・版を固定し直す（旧印の再利用ではない）。固定宛先は 12/21 04:5x UTC に2ホストとも証明書検証に合格（送信内容なしの GET）。
- 保存役の書込み予行（新規）: `drive inspected` の直後・公開行の前に、`LFREHR01` + 乱数の 4096 バイトを固定名 `BOXP-1347-rehearsal.bin` で新規作成 → 属性（md5・非共有・大きさ、sha256 はあれば）→ 範囲取得で全量照合 → 返された ID だけ `DELETE`（204）→ 同じ ID が 404。保存役の固定値の投影がある起動では行わない。失敗時は作成 ID があればその削除を1回だけ試み、`boxp-1285 store rehearsal failed at=… status=… created=… deleted=…` を出して公開せずに終了1（保存許可は未使用、capture には進めない）。成功時は `boxp-1285 store drive rehearsed bytes=4096`。
- 送信部（`langfuse-oauth.mjs`）: 204 は1ファイルへの DELETE、404 は1ファイルの属性 GET（従来の root と、削除後の確認）だけ許す。
- 復元役が使う MinIO バイナリは、合成予行で検証済みの `a9e0dbb7` のまま（本番 MinIO は #2052 以降 `d55f7d1f`）。

仕様: 同ノートの「BOXP-1347 実Driveへの書込み予行」。Lean・TLA+: 使わない（外部応答で決まる直列処理。規則は「作成 ID があれば削除を1回」だけで直接試験で確かめる。並行する書き手はいない）。

### 段階

| 段階 | 内容 | 次へ進む条件 | 失敗時 |
|---|---|---|---|
| prepare（本PR） | 管理4役が待機、保存役が読取確認と書込み予行 | `drive rehearsed` がちょうど1行・保存PodのUID不変・4 Podの実体と公開行が一致 | 固定せず withdrawn。合成ファイルが残れば本人へ報告 |
| capture | 印を固定し、次の定時監査1回だけ取得 | 取得・保存・復元役への引渡し | 再試行せず withdrawn |
| restore | 権限・経路を外し、隔離復元・全件照合・再起動・期限処理 | 検証結果が出る | withdrawn |
| withdrawn | 一時構成の実体0件・正常性確認 | — | — |

### 試験

```
node --test tests/chainsaw/langfuse/{rehearse,direct,drive-http,oauth}.test.mjs
node --test --test-concurrency=1 tests/chainsaw/langfuse/*.test.mjs   # 219件: 成功211・失敗0・skip8
bb tests/chainsaw/langfuse/run-config.bb
bb tests/chainsaw/langfuse/manager-probe.bb
```

追加した試験（`rehearse.test.mjs` 8件、`drive-http.test.mjs` の TLS 予行2件）は実装前に失敗することを確かめた（関数未定義、送信部が 204 を拒否）。

### マージ前の確認

- 両 Application の同期・正常、StorageClass `langfuse-longhorn` の UID と3巻 Bound、MinIO Ready・再起動0、専用名の未使用、監査 CronJob の worker digest が `04f55e1f` と一致。
- 反映は 01:05 UTC 以降・同日中に capture まで進められる時刻（管理4役の待機は最長6時間）。

## 追補: #2094 レビューP2の反映（2026-12-21 UTC）

- 最後の PUT の応答が失われた・拒否された場合は `created=unknown`（Drive 側に作成済みの可能性）と記録し、本人報告の対象にする（仕様 決まり6、例6・7）。
- 保存Podの公開用コンテナの待機上限を 60 秒から 900 秒（`publicWaitMs = 15 × driveRequestMs`）へ。公開前の Drive 要求は最大14件×60秒のため（仕様 決まり7）。
- Pod を跨ぐ予行1回の印は承認済み7操作の外なので追加しない。descheduler の DefaultEvictor は所有者のない Pod を退避しないため、自動の再作成経路は手動削除後の selfHeal のみ。残りは CD-03 の照合（UID・予行行ちょうど1件）で止める。
- 変化はコード CM（`boxp-1285-code-68249ef619`）だけで、名前・権限・Calico・投影は不変。Lean・TLA+ は対象外（外部応答で決まる直列処理と定数の関係のみ、直接試験で確認）。

```sh
node --test tests/chainsaw/langfuse/rehearse.test.mjs   # 追加3件: 実装前に失敗→実装後に成功
node --test --test-concurrency=1 tests/chainsaw/langfuse/*.test.mjs   # 222件: 成功214・失敗0・skip8
bb tests/chainsaw/langfuse/run-config.bb
bb tests/chainsaw/langfuse/manager-probe.bb
```

## 結果: 実Drive書込み予行は失敗し、撤去する（2026-12-21 UTC）

- #2094 を 05:23 UTC にマージし、05:27:37 に4役 Pod が起動（保存Pod UID `d5d6693d`）。
- Loki（codex-drive-backup, 05:20–06:00 UTC）の保存役: `drive inspected`（05:27:40）→ `rehearsal failed at=session status=200 created=false deleted=false`（05:27:42）。`drive rehearsed` は0行。
- `at=session` は、開始要求が 200 で Location ヘッダ（文字列）を返した後、その Location が固定の正規表現（`https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&upload_id=[A-Za-z0-9_-]+` 完全一致）に合わなかったことだけを意味する。この段階では PUT を一度も送っていないため、Drive 側にファイルは作られていない（resumable はアップロード完了時に作成）。削除の試行も不要だった。
- BOXP-1285 の実退避が許可使用から2秒以内に失敗したのも、同じ Location 照合で止まったと考えるのが最も整合する（同じ正規表現が当時からあった）。
- CD-03 に従い固定（capture）はせず withdrawn へ。予行は承認された1回を使ったので、照合を直した再予行・実退避には本人の新しい承認が要る。
- 本 PR: `run.json` を `withdrawn` にし、両 namespace の `boxp-1285.yaml` とその kustomization 参照を削除（`run-config.bb` OK、kustomize 出力に一時構成0件）。監査 CronJob は #2099 で `serviceAccountName: default` 済みで、取得パッチはそもそも入れていない。

## 再予行のための一時構成の再作成（CD-04、2026-12-21 UTC）

- 本人選択①（reply_id=fd5b7d04）で、#2101（Location 構造照合）入りの main から #2094 相当の一時構成だけを再作成する。予行は追加1回のみ、実退避は本票通算で最大1回（枠加算なし）、失敗時の再試行なし。
- `run.json` を #2094 と同じ `prepare`・`service`・固定宛先 `172.217.112.4` に戻し、`run-config.bb --write` で両 namespace の `boxp-1285.yaml` を生成し直し、両 kustomization に参照を戻した。#2094 の生成物との差分は保存側コード ConfigMap `boxp-1285-code` の中身（#2101 の照合修正）だけで、langfuse 側は完全一致。名前・権限（SA2・Role3・RoleBinding3の名前限定7操作）・Calico 5件・Drive 資格投影（保存役のみ）は不変。
- 固定宛先は 12/21 06:0x UTC に2ホストとも証明書検証に合格（送信内容なしの GET）。
- CD-03 を今回の保存 Pod・今回の予行に適用する: 固定前に保存 Pod の UID 不変、Loki の `drive rehearsed` ちょうど1行・`rehearsal failed` 0行を確認。満たさなければ固定せず withdrawn。
- 排他: BOXP-1182（Kubernetes 1.37.4 の7台逐次更新）が実施中で、langfuse MinIO のある golyat-3 も退避対象。予行中・実退避中の Pod 再作成を避けるため、BOXP-1182 の全台更新完了と Pod 安定を確認するまでマージしない。
- TLA+/Lean: 不使用（構成の再生成のみで新しい規則なし。照合の仕様と試験は #2101 で扱った）。

検証: `bb tests/chainsaw/langfuse/run-config.bb` OK、`bb tests/chainsaw/langfuse/manager-probe.bb` OK、`node --test --test-concurrency=1 tests/chainsaw/langfuse/*.test.mjs` 232件（成功224・失敗0・skip8）。

## 再予行の結果と固定（capture、2026-12-21 UTC）

- #2102 を BOXP-1182（7台逐次更新）の Done と全 Node Ready・cordon なし・MinIO と両 namespace の Pod 安定を確かめてから 12:17:38 UTC にマージ（`93d2e594`）。4役 Pod は 12:21:28 に起動（待機期限 18:21 UTC）。
- CD-03 の照合: 保存 Pod `boxp-1285-store` の UID `b574e266-a3f5-43f1-a85c-1fe3cbeda765` は公開行の uid と一致し、再起動0・再作成なし。Loki（namespace codex-drive-backup, 12:15–12:25 UTC）で `drive inspected`（12:21:31）→ `drive rehearsed bytes=4096`（12:21:37）がちょうど1行、`rehearsal failed` は0行。#2101 の Location 構造照合で、実 Google API の作成・検査・そのIDだけの削除が通った。予行は CD-04 の1回を消費した。
- 4 Pod の実体（前後2回、20秒間隔）と Loki の公開行（Pod・コンテナ・ノード・ログファイル名）を `langfuse-pins.mjs` に渡し、`run.json` を capture に固定した。印: permit `ef528bcc…`/801617026、store `a64cd8d4…`/801616302、peers `606d2b8a…`/801616301。照合値 `5f291438…`。4 Pod とも golyat-2、2コンテナとも再起動0、公開用コンテナは終了0。
- 生成物の #2085 との差分は、印の UID・resourceVersion、照合値、取得側コード ConfigMap 名（`boxp-1285-code-68249ef619`、#2102 で配備済み）だけ。監査 CronJob のイメージは同じ worker `04f55e1f`、予定・コマンド・既存の環境変数とマウントは変えない（`run.test.mjs` 12件成功）。
- 反映時刻: 毎時20〜45分。管理4役の待機期限から、使える最後の定時監査は 17:17 UTC（反映は 16:45 UTC まで）。間に合わなければ反映せず withdrawn。復元 Pod の起動 12:21 は 01:05 UTC 以降で、取得を同日中に行えば翌々日 00:00 UTC の期限処理まで寿命48時間に収まる。
- 実退避は本票通算で最大1回、失敗しても再試行しない（CD-04）。
- Lean・TLA+: 不使用（固定値の差替えのみで新しい規則なし）。

## 実退避（1回限り）の結果と restore への移行（2026-12-21 UTC）

- #2104 を 12:33:23 UTC にマージ（`3c71b8cd`）。13:17 UTC の定時監査 Job `langfuse-retention-29964317` は Complete（retention・api とも終了0・再起動0）。Loki（namespace langfuse）で `capture=done stage=transfer`、`api stage=closed`（13:18:28）。
- 保存役（UID `b574e266…` 不変・再起動0）: 13:18:01 `drive reinspected` → 13:18:14 `permit spent` → 13:18:20 `read back` → `sealed bytes=9584482 sha256=d551f493…` → 13:18:23 `delivered`、`finished verified=true empty=true after=delivered`。転送役・管理役も同じく `verified=true empty=true`、4役とも終了0・再起動0。
- 復元役: 13:18:28 `delivered` → 13:18:29 `isolated` → 復元後の走査（first: 0件、next: finished=1 objects=313）。Pod は観測を続けている（寿命は 12:21 起動から48時間）。
- 2つの印（permit `ef528bcc…`、store `a64cd8d4…`）は `spent: "true"` かつ immutable。実退避は CD-04 の1回を消費した。
- このPRで `run.json` を restore にする。langfuse 側の一時構成と監査 CronJob への取得パッチを全て外し、codex-drive-backup 側は復元 Pod・それが参照するコード ConfigMap と peers ConfigMap、送受信を全拒否にした通信制限だけを残す。復元 Pod・コード・peers の定義は capture 時と完全一致（再作成なし）。
- 次: 同期後に権限・印・Drive 投影・他3 Pod・監査パッチの消失、CronJob SA=default を確認。復元 Pod で再起動後の照合・期限処理（12/23 00:00 UTC）・作業域の空を確認してから withdrawn、取得から48時間以内（12/23 13:18 UTC まで）の廃棄を確認する。
- Lean・TLA+: 不使用（既存の段階定義に沿った生成物の切替のみで新しい規則なし）。

## 隔離復元の期限処理と全撤去（withdrawn、2026-12-23 UTC）

- #2106 を 12/21 13:34:35 UTC にマージ（`faf8ccf3`）。langfuse 側の一時構成・監査 CronJob の取得パッチ・権限・印・Drive 投影・他3 Pod の消失と、CronJob の SA=default を確認した。
- 復元役（UID `81724910…` 不変・再起動0）の Loki（namespace codex-drive-backup）: 再起動後の全件照合を通過 → 12/21 14:20:50 `restarted scanner: one hour verified`（samples=61）→ 12/23 00:00:00 `post-expiry list and control verified` → `boxp-1285 restore finished verified=true empty=true after=isolated`。Pod は終了0で Succeeded。
- 期限後の一覧は対照1件だけで本文も一致し、作業域は空。消失の証拠は一覧上までで、物理消去は主張しない（仕様ノートのとおり）。
- このPRで `run.json` を withdrawn にし、残っていた復元 Pod・コード ConfigMap・peers ConfigMap・通信制限の定義を削除する。langfuse 側は #2106 で撤去済みのため変更なし。
- 次: 同期後に両 namespace の boxp-1285 名の実体0件、両 Application の Synced/Healthy、撤去後の定時監査 Complete を確認する（廃棄期限 12/23 13:18 UTC）。
- Lean・TLA+: 不使用（構成の削除のみで新しい規則なし）。
