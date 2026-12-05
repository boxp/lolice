# vrchat-unity-gpu-trial（BOXP-920 TD-09、一時・撤去中）

golyat-3 の内蔵 GPU（Alder Lake-N、HWE 6.8 の i915）で Unity の UI Toolkit（VRChat SDK パネル・上部ツールバー）が描けるかを確かめた隔離環境。
結果（段階1 `gpu-ok`、段階2b `vgl-ok`）を受けて GPU 描画は本番 `argoproj/vrchat-unity` へ移した（CD-11、仕様 vault `Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md` §7）。
技術的な検証が済んだため、試験の Unity・cloudflared・入口用 Secret・Service・NetworkPolicy・init・確認 Job の部品は撤去した。

- 残しているもの: 名前空間と PVC 2 つ（`gpu-trial-home`・`gpu-trial-project`）だけ。`gpu-trial-home` に試験環境で有効化された Unity ライセンスの情報が残り得るので、その扱いが決まってから名前空間ごと外す。Pod は無く、PVC はどこにもマウントされない。
- `intel-device-plugins/intel-gpu-plugin-golyat-3-trial` は本番 vrchat-unity が `gpu.intel.com/i915` を使うので残す（名前は試験時のまま）。
- 入口 `vrchat-unity-gpu-trial.b0xp.io`（arch `terraform/cloudflare/b0xp.io/vrchat-unity/gpu-trial.tf`）は、この撤去が同期した後に arch 側で外す（Secret の元 SSM を先に消すと ExternalSecret が失敗するため順番を守る）。
