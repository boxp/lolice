# BOXP-1336 段2: 通常音声のHaas切替

- 段2仕様と両BFFの実装を確認し、homeの明示された通常マイクとG2通常音声をクラスタ内Haasへ切り替える。Studio、watch、旧homeとRealtimeは既存経路を維持する。
- 両BFFに `KOHAKO_HAAS_URL` を設定し、既存 `KOHAKO_STT_URL` とWhisperの配備・通信を残す。G2はHaas URLで途中認識が有効になり、`KOHAKO_STT_PARTIAL` は未設定のままにする。
- Calicoは両BFF PodからHaas TCP 8080への送信と、Haas側の対応する2送信元からの受信のみを追加する。
- 先にレンダー検査を更新して失敗を確認し、設定変更後に成功を確認する。段1の検証Pod撤去、Whisper、Haasのリソース・固定成果物の検査を維持する。
- 問題発生時は両BFFの `KOHAKO_HAAS_URL` を除去してWhisperへ戻す。通信許可も元に戻し、Whisperの確定と字幕停止を確認する。
- マージ前にImage Updaterによるhome Web・BFFとG2の更新を確認する。反映後は合成音声で途中・確定、長文、遅延、取消と負荷を調べ、本人認証が必要な範囲と実機の未確認点を明記する。
