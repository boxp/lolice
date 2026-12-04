# Kohako Studio (BOXP-441)

Cloudflare Access の Owner と codex-workspace の専用 audience の投影 token のみを受け付けます。Hermes API key は ESO で単一 Secret から取得し、STT は設定しません。TTS は同 namespace の AivisSpeech Engine（CPU、`kohako-studio-tts`、声はコハク／ノーマル、ACML 1.0）を BFF からのみ呼びます（BOXP-522）。Access AUD は arch の kohako_studio Access application(arch#14517)の値です。イメージは web（`kohako-studio-web`）と BFF（`kohako-studio-bff`）に分かれ、Argo CD Image Updater がそれぞれの `sha-` タグを `.argocd-source-kohako-studio.yaml` に書きます。BFF のタグは arch の `apps/kohako-studio/bff/` が変わった時だけ作られるため、画面だけの更新では BFF の Pod は入れ替わりません（BOXP-1036）。

## 可用性（BOXP-511）

web は 2 replicas、BFF は PVC と単一 writer のため 1 replica に分離する。旧 Deployment の prune に伴う PVC 再接続時は一度 API が停止する。ロールバックはこの変更を revert する。


## BFF の配置（BOXP-1041）

BFF は golyat-3 を **優先**（preferred nodeAffinity）するだけで、固定はしない。入れ替えのたびに別ノードへ移ると Longhorn の付け替えで停止が約 2 倍になるため（11-27〜12-04 の 86 回: 同じノード平均 17 秒、別ノード平均 35 秒）。golyat-3 が故障・drain（退避）・余力不足の時は他の amd64 ノードへ自動で載る（cordon は新しい配置を止めるだけで、稼働中の BFF は動かさない）。次の入れ替えでは golyat-3 が優先されるが、preferred は他のスケジューラの採点と合算されるため、実際の配置先は配備後に確認する。descheduler は PVC 付き Pod を退避しない。優先先を変える時はボリュームの replica があるノード（`kubectl -n longhorn-system get replicas.longhorn.io -l longhornvolume=<pv>`）から選ぶ。ロールバックはこの変更を revert する。
