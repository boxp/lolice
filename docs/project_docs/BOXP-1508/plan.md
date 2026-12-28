# BOXP-1508: ARK サーバーの OOMKilled 再起動と当面の停止

## 原因

ARK 自身の上限 (16Gi) 超過ではない。golyat-4 で動画生成中の ComfyUI (上限 72Gi) がノードの
メモリ (93.8GiB、swap なし) を使い切り、ノード全体の OOM で ARK が先に強制終了された。

| | 12/25 03:04:57 UTC | 12/27 23:58:37 UTC |
| --- | --- | --- |
| ARK の使用量 | 12.1GiB (平坦) | 12.0GiB (平坦) |
| ARK の Pod が上限に当たった回数 (memory.events max) | 6577 のまま | 6577 のまま |
| golyat-4 の空き (15 秒間隔の最小) | 4.6GiB | 6.4GiB |
| ComfyUI の強制終了 | 8 秒後 | 5 秒後 |
| ARK のプレイヤー数 | 0 | 0 |

限界: カーネルの OOM 記録の本文は Loki に無く、ノードにも入れないため未確認。上の判断は、ARK の
上限到達が増えていないことと、同じ時刻のノードの空きからの消去法による。

## 決定

本人の選択により、ARK サーバーを当面停止する。golyat-1 への移設 (PR #2269) は行わない。

## 変更

- `argoproj/ark-survival-ascended/deployment.yaml` の `replicas` を 1 から 0 にする。
- PVC (`ark-server-data-claim`)、Service、Secret、イメージ、メモリの設定は変えない。

## 停止の手順と安全性

- マージの直前に、ログの `players=0` かつ `conns=0` が続いていることを確認する。接続者がいる、または
  確認できないときはマージしない。
- コンテナは SIGTERM を受けると RCON で `Saveworld` → `DoExit` を行う。2026-12-21 の停止では保存が 2 秒、
  終了まで 7 秒で、猶予 30 秒に収まった。
- 停止後に、保存と正常終了のログ、Pod が 0 のまま再作成されないこと、PVC が Bound のままで
  あることを確認する。

## 停止中の影響

- 停止中はボリュームが切り離されるため、Longhorn の日次バックアップは新しく作られない
  (`allow-recurring-job-while-volume-detached` が false)。既存のバックアップは残る。

## 再開

本人の指示があったら `replicas` を 1 に戻す PR をマージする。過去の例では起動に 20〜35 分かかる。
golyat-4 で動くと同じ巻き添えが起こり得るので、再開時に配置を改めて決める。
