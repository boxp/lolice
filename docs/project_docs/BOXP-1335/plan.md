# BOXP-1335: 字幕用認識の段1並行配備

## 範囲

Whisper と既存の接続先を維持し、even-g2-lab に Haas の Deployment 1 台と別 ClusterIP を追加する。CPU 2、メモリ上限 2Gi、Linux amd64、既存の音声認識と同じ golyat-4 に限定する。Haas に接続できるのは検証用に分離した home BFF のみ。既存の G2 と home のアプリ、通信許可、接続先に変更はない。Pod の標準出力と標準エラーを破棄し、音声・認識文をログに残さない。辞書や試験入力はリポジトリへ置かない。

## 固定物と検証

- [speech.cpp v0.20.0 CPU Linux x64](https://github.com/nyosegawa/speech.cpp/releases/tag/v0.20.0): アーカイブ SHA-256 `656efca32843612ef119de566b90fbe0599b9d451b647144cdb102903b2ac7e9`。取得したアーカイブのハッシュを照合。
- [Haas Q8_0](https://huggingface.co/sakasegawa/Haas-ja-v1.5-GGUF/tree/ddee7137f2df76c246607664c136d2a29aba30a2): モデル SHA-256 `33e969d6609e7f511b2bdadbbe32630ce86ec68f179c9d8ee51639d07aea294b`。取得したモデル本体のハッシュも照合。init で両方を照合し、不一致ならサーバーを起動しない。
- 実行イメージは Python 3.12 slim の linux/amd64 manifest digest に固定。実イメージの libc とローダーを取り出して配布バイナリの `--version` とモデルの読み込み・ローカル health 応答を確認した。完全なコンテナ起動と対象ノードでの動作は別途検証する。
- 仕様由来テストを実装前に実行し、Deployment 不在で失敗することを確認。kustomize 描画、対象・ポートの制限、ハッシュ不一致を検査する。

## 段0からの引き継ぎと未実施事項

段0（BOXP-1332/1333）は Haas の CPU 2・2Gi での速度を測定したが、20条件のうち5条件で精度基準を満たしていない。段1では同じ20条件の CER、初回途中結果2秒以内、10秒以内の発話の確定中央値1.5秒以内、メモリ余裕と llama-server 応答を比較する。12語の辞書は非公開入力とし、保護あり・なしを比較する。合成音声だけを使い、音声・認識文をログや外部へ出さず、実送信しない。

## 検証手順

1. 反映直前に golyat-4 の割り当て余力、メモリ、既存 Pod の状態と llama-server の応答を記録。Argo CD 同期後に両 Deployment の Ready、Whisper の接続先と再起動数を確認する。
2. 検証用の独立した ClusterIP `kohako-haas-verify.kohako-studio.svc.cluster.local:8080` は既存の検証者にのみ開く。現行 home BFF イメージの createAuth、createApp を使い、TokenReview で verifier を確認する。POST /kohako/api/v1/transcriptions 以外は拒否する。会話用の空オブジェクトだけを渡し、Hermes の鍵、本人データ、外向きの経路は持たせない。
3. 16 kHz モノラル PCM に対する BFF の WAV 変換後に、Whisper の引数を捨てて Haas の固定先に送る。辞書なしを基準とし、比較時だけ X-Haas-Keywords に12語のJSON配列のBase64、X-Haas-Guard に true または false を指定する。トークン・辞書はログやコマンド引数に残さない。
4. 合成音声試験中も再起動、OOM、メモリ、llama-server 応答を監視する。実測値は非公開の作業記録へ集計する。終了時に検証用BFFとその通信経路を撤去する。

Calico は init と実行コンテナを分けて送信制御できず、Pod 全体に DNS と公開 HTTPS が許可される。実環境でポリシーの実効と情報流出防止を確認する必要がある。

再起動・OOM・既存負荷悪化・情報流出時は Haas の Deployment を撤去し、Service と専用ポリシーも後続で撤去して既存 Whisper と負荷の復旧を確認する。段2への移行は含まない。

## 試験後の構成

上記は段1試験時の手順。終了時に検証用BFFのDeployment、Service、ConfigMap、NetworkPolicyとアダプターを撤去し、Haas側のIngressを空にする。Haasは既存Whisperと並行稼働させ、通常のアプリから接続できない状態を維持する。過去の検証用コードと試験は #2075 を参照。反映後は両Applicationの同期、検証用リソースの消失、WhisperとHaasのReady、再起動数を確認する。
