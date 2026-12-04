# BOXP-1029: kohako-home の試用音声 Drama-3 を撤去する

本人承認「はい」（家経由）。仕様: vault `Projects/kohako-home/tts-trial-voice-spec.md`（撤去後の決まり）。

## 変更

1. boxp/arch `apps/kohako-studio`（先に反映）
   - 画面: 設定「読み上げの声」から「Drama-3（試用）」と Fish Audio の注記を外す。保存値 `drama3` は未知の値としてコハクへ戻す。
   - 読み上げ: Drama-3 専用の分岐（区切りをまとめない・同時 1 件・本文即表示・失敗時に送信待ちを止めない）を外す。TD-02 の 90 秒上限・コハク 8 秒の本文表示は残す。
   - BFF: 試用声のクライアント・`KOHAKO_TTS_DRAMA3_URL` の読み込み・GET `?voice=drama3` の試用声状態を外す。撤去前の画面が送る `voice: 'drama3'` は互換としてコハクで 200。
2. boxp/lolice `argoproj/kohako-studio`（arch の配備後）
   - drama3 の Deployment・Service・起動 ConfigMap・NetworkPolicy、BFF の `KOHAKO_TTS_DRAMA3_URL` を外す。
   - モデルデータの PVC `kohako-studio-drama3-data` は残す（削除しない）。Loki は触らない。PriorityClass `opportunistic-trial` は共用設定として残す。

## 確認

- テスト: 仕様の表から作った web/bff のテストを先に失敗させてから実装（web 951 / bff 494 成功）。
- 配備後: `verify/home/voice715.mjs` で `VOICE=drama3`（撤去前の保存値）と既定（新規設定）の両方がコハクで読み上げることを実画面で確認。PVC と Loki が残っていることを記録。

## Lean / TLA+

使わない: 保存値・要求値を声へ写す入力→出力の対応だけで、状態と順序の規則がないため。
