# BOXP-1041: BFF 入れ替えで送信を受け付けられない時間を短くする（案B）

## 目的
kohako-home の BFF（1 レプリカ・Recreate・Longhorn RWO）の入れ替え時に、不要なノード移動とボリューム付け替え待ちを減らし、発言を受け付けられない時間を短縮する。単一 writer・欠落/重複防止・認証・Web/BFF 分離は変えない。

## 現状の切り分け（読み取りのみ、Prometheus kube-state-metrics と Loki の Longhorn ログ、11-27〜12-04、BFF Pod 86 回）
- 同じノードに再配置: 21 回、作成→Ready 平均 17 秒。別ノードへ移動: 65 回、平均 35 秒。差はコンテナ開始前（ボリューム付け替え）。
- 移動の原因: BFF が「web のいるノード」を優先しており、web は 2 ノードに分散するため毎回どちらかへ載る（web と同イメージだった頃の名残、BOXP-1036 で分離済み）。
- 長い回の内訳:
  - 12-03 08:37 73 秒（golyat-1→3 へ移動）: detach 約 36 秒＋attach/mount 約 33 秒 = ボリューム付け替え。
  - 12-04 11:13 76 秒・12:11 81 秒（同じノード）: ボリュームは 3〜7 秒で mount 済み、残り約 70 秒は新イメージの取得待ち。
  - 12-04 09:46 241 秒（golyat-3 の drain による退避）: 旧 Pod の停止 29 秒→detach→golyat-2 で mount まで 108 秒、その後コンテナ開始まで約 127 秒（イメージ取得とみられる。drain 中で 30 以上の Pod が同時に移動）。

## 変更
- `argoproj/kohako-studio/deployment-bff.yaml`: web への preferred podAffinity を外し、golyat-3 への preferred nodeAffinity（weight 100）にする。required/nodeSelector は使わない（CD-01）。
- 候補と判断:
  - 採用: hostname への preferred nodeAffinity。既存の TTS と同じ方式。golyat-3 は現在の配置先でボリュームの replica を持つ。
  - 不採用: required/nodeSelector（CD-01、故障時に載らない）／現状維持（7 割移動）／affinity なし（スコア次第で移動）／ノードにラベルを付ける（クラスタ外の手作業が増える）／RollingUpdate（同時 2 台で単一 writer が崩れる）／imagePullPolicy の変更（新イメージは常に取得が要り、同じノード・新イメージでも 3〜13 秒が大半で効果が小さい。長い取得待ちの原因は別途観測）。
- descheduler は `ignorePvcPods: true`、nodeAffinity は required のみ対象なので、退避先から勝手に戻されない。

## 検証
- 隔離試験（kind 4 worker、pause イメージ）: 旧設定は web と BFF を 12 回入れ替えて 10 回移動、新設定は 0 回。優先ノードの drain・余力不足・ノード停止（約 5 分の taint 退避後）で別ノードに載って Ready、戻した後の次の入れ替えで優先ノードへ戻る。Longhorn の付け替えは試験対象外。
- 本番: 反映時の 1 回（golyat-3 にいるので同じノードの見込み）と、次の通常の BFF 配備で、旧 Pod の停止開始（Killing）→新 Pod の Ready を受付不能区間として、新 Pod の作成→Ready を起動時間の内訳として、ノードとともに記録する。比較元は BOXP-1036 の分離後の通常配備（drain を除く）とし、イメージ取得の長さは kubelet の Pulling/Pulled 時刻で分けて見る。対応する事前記録がない条件は「効果は未確認」と書く。本番での検証目的の停止・退避はしない。
- 補足: 上の「残り約 70 秒は新イメージの取得待ち」「約 127 秒（イメージ取得とみられる）」は mount 完了からコンテナ開始までの残り時間からの推定で、Pulling/Pulled の時刻では未確認。CPU 余力不足の kind 試験の記録は Running まで（Ready は pause イメージで probe なし）。

## Lean / TLA+
使わない。配置の優先設定の変更で、独自の状態機械や順序の規則がない。挙動は kind の試験と本番の前後実測で確かめる。
