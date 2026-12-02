# BOXP-909: Obsidian Git Mirror の同期障害復旧・アラート・再発防止

## 原因
2026-12-02T04:32Z の codex-workspace Pod 置き換え（Recreate）で、PID 1 の bash が SIGTERM で終わらず猶予 60 秒後に SIGKILL され、
周期途中の git が `~/.obsidian-git-mirror/index.lock` を残した。以後毎周期 `read-tree failed`（コンテナは Running のまま約 70 分未反映）。

## 対策（仕様: vault Projects/BOXP-877/spec.md 7 章）
1. flock 取得後に残った git の lock を消す（自己回復。flock を取れない周期は何もしない）
2. `loop` は SIGTERM で周期の終わりを待って終了（待機中は即終了）
3. 周期ごとに `metrics.prom`（時刻・連続失敗数・結果の種類だけ）を書き、ai-ops-metrics が配信
4. PrometheusRule: 連続失敗（Failing）・成功途絶（SyncStalled）・観測欠落（MetricsMissing）を既存 Hermes/warning 経路へ

## 維持するもの
非公開範囲、秘密除外、変更時のみ push、削除非伝播、flock 排他、競合停止。強制 push・データ削除・新権限なし。

## 検証
- tests/obsidian-git-mirror/mirror-test.sh（E17〜E22）、promtool（E23〜E26）、ai-ops-metrics unittest
- 配備後: metrics の scrape、idle で無発火、Alertmanager への試験アラートで発火→解消の配信
