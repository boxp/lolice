# BOXP-900: Hermes に Google OAuth 接続の暫定 hostAliases を適用する

## 背景
BOXP-899: Pod CIDR 192.178.0.0/16 が Google の 192.178.0.0/15 と重複し、hermes-agent Pod で
oauth2.googleapis.com が 192.178.226.95 に解決されると OAuth トークン更新が接続タイムアウトし、
カレンダー登録が失敗した。codex-workspace (#1334) / drive-broker (#1500) には同じ回避がある。

## 変更
- `argoproj/hermes-agent/deployment.yaml` に oauth2.googleapis.com → 172.217.221.95 / 172.217.112.4 / 172.217.119.4 の hostAliases を追加（既存2 Pod と同じ値）。
- 他 Pod、クラスタ CIDR / DNS 本体、資格情報、予定の書き込みは対象外。

## 事前確認
2026-12-01 hermes Pod から 3 IP とも SNI=oauth2.googleapis.com・証明書検証ありで HTTP 応答（約0.1秒）。

## 配備後確認
- Pod 復帰（Recreate、旧 Pod 停止が滞っても強制 kill しない）
- Pod 内 /etc/hosts 反映、TLS 検証付き OAuth 接続、カレンダー読取（書き込みなし）

## 撤去条件
BOXP-635 の恒久策完了後、または 3 IP とも応答しなくなったとき。

仕様先行/Lean/TLA+: 設定のみの変更で状態遷移の規則が無いため対象外。
