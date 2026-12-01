---
name: nature-remo
description: "Use when the Owner asks about home appliances (air conditioner, ceiling fan) via Nature Remo: list appliances/signals, read room sensors, or send an Owner-confirmed command."
---

# Nature Remo（エアコン・シーリングファン）

公式 Cloud API を `/opt/data/scripts/nature_remo.sh` で直接呼ぶ。MCP は使わない。
現行仕様: vault `Projects/kohako-nature-remo/spec.md`。

## 読み取り（いつでも可）

- `nature_remo.sh status` … トークンの有無・許可済み家電（通信なし）。終了3なら未設定。
- `nature_remo.sh list` … 家電と信号の id 一覧。エアコンの「Remoが最後に送った設定」は実機の現在状態ではない。
- `nature_remo.sh sensors` … Remo 本体の室温・湿度など（測定時刻つき）。

## 送信（本人の明示の指示があるときだけ）

1. まず `--execute` なしで実行し、「未送信（確認用）」の内容を本人に見せて確認をもらう。
2. 本人が了承したら、同じ命令に `--execute` を付けて **1 回だけ** 実行する。
   - `send --appliance <家電id> --signal <信号id>`（シーリングファンなどの赤外線信号）
   - `aircon --appliance <家電id> [--power on|off] [--mode auto|blow|cool|dry|warm] [--temp 26] [--vol 1..6|auto] [--dir 1..5|swing]`
     - 使える値はモードごとに違う（`list` の「cool: 温度 18〜32 / 風量 … / 風向 …」の行）。auto と dry の温度は相対値（例 -2〜2）。
     - 温度・風量・風向を変えるときは `--mode` も付ける（付けないと全モード共通の値しか通らない）。
3. 結果の伝え方:
   - 「送信受付」= Remo API が受け付けただけ。家電が動いたかは未確認と必ず添える。
   - 「送信結果不明」(終了7) / 「拒否」(終了4/5/6) のときは **自分で再実行しない**。理由をそのまま本人に伝える。
   - 「トグル信号」の注意が出たら、今の状態を本人に確かめてから送る。

## してはいけないこと

- 自動の再試行・連打・ループ・cron からの送信（例外は下の「起床前の空調予約」だけ。自分で cron job を作って送らない）。
- 許可リスト（`/etc/nature-remo/allowlist.edn`、lolice の PR でだけ変わる）にない家電・信号を送ろうとすること。
- トークンの値を表示・保存・転記すること。トークン未設定なら「本人が home.nature.global で発行し、
  SSM の `/lolice/hermes-agent/nature-remo-token` に保存する必要がある」と伝える。

## 起床前の空調予約（BOXP-797、BOXP-835 で有効）

`/opt/data/scripts/nature_remo_wakeup.sh` が、9 時の起床前（8:30、毎日）に寝室のエアコンと Fan を季節に合わせて 1 日 1 回だけ動かす
（エアコン 暖房28℃ / 冷房26℃ → Fan off → 65 秒 → Fan 暖房用on / 冷房用on）。現行仕様: vault `Projects/kohako-nature-remo/wakeup-spec.md`。
設定 `/etc/nature-remo/wakeup.edn` は本人承認済みで `:enabled true`、cron job「Nature Remo 起床前の空調（寝室・通知なし）」が 1 件だけ。設定の変更は lolice PR だけ。予約を手で `run` したり強制実行したりしない。

- 見る: `nature_remo_wakeup.sh status`（有効/無効・休止・直近の結果）、`nature_remo_wakeup.sh plan --date YYYY-MM-DD`（その日に何をするか、送信なし）。
- 止める（本人に「明日は止めて」「しばらく止めて」と言われたら確認なしでよい）: `nature_remo_wakeup.sh pause --until YYYY-MM-DD`、期限なしは `pause`。
- 再開は本人の指示で `nature_remo_wakeup.sh resume`。
- 予約の `run` を手で `--dry-run` なしに呼ばない・cron job を自分で足したり時刻を変えたりしない（変えるのは PR と register-job.sh）。
- 予約が「stopped」（拒否・結果不明）で止まっても再送しない。`status` の結果を本人に伝え、実機は本人が見る。
