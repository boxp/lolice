# 週枠係数の再評価

現行仕様 `Projects/model-usage-attribution/quota-estimate-spec.md` 5章のうち、1モデルの到達状態を Lean で扱う。

|規則|定理|
|---|---|
|保留中に到達したら通知する|first_hit|
|到達が続く間は再通知しない|sustained|
|不明なら状態を変えず通知しない|gap|
|正常な未達で保留に戻す|rearm|
|到達済みから未達を含まない任意の列で通知しない|no_repeat|

リポジトリ直下から Lean 4.36.0 で表を照合し、Babashka で再生する。

```sh
lean --run tests/quota-estimate/Reevaluation.lean | diff -u tests/quota-estimate/steps.edn -
bb tests/quota-estimate/quota-estimate-test.bb
```

両初期状態から到達・未達・不明の全列を深さ6まで実装に流し、各手の状態と通知を比較する。この一致を超える実装の保証はない。集計、永続化、スクレイプ、配送、実並行は証明に含まない。収集は既存の flock で直列化し、状態と指標を同時に置き換えるため、TLA+ は使用しない。

集計は別の例で確認する。Prometheus での発火期間・別名の扱いは `argoproj/prometheus-operator/tests/run-promtool-tests.sh` で確認する。
