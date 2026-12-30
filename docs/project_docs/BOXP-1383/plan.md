# BOXP-1383: static-policy を2つの job に分ける

- 目的: Manifest Validation で最後に残りやすい `static-policy`（直近成功 40 run の中央値 358 秒）を、検査を減らさずに短くする。
- 変更: `Repository static tests`（中央値 221 秒）だけを新しい job `static-tests` へ移す。残りの検査は `static-policy` に据え置く。
- 必須判定: `static-tests` を `status-check` の `needs` に入れる。どちらの job も条件なしで全 PR に走る。
- 道具: `static-tests` にも固定版の kustomize と Babashka を入れる。kustomize が無いと `ticket-usage-test.sh` が build の確認を黙って省くため。
- 確認: 別の検証 PR で片方ずつわざと失敗させ、`status-check` が失敗することを見る。検証 PR は merge せず閉じる。
- 対象外: `static-tests` の中をさらに分けること、`grafana-docker`・`chainsaw`・`calico-upgrade` の変更。
- merge 前に本人確認を取る（CI 定義の変更、BOXP-937 D-4）。
- Lean・TLA+: job の配線だけで、順序で変わる状態を持たないため使わない。
