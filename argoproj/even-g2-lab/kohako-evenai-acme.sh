#!/bin/sh
# BOXP-1040 (CD-05): kohako-evenai の証明書を lego (DNS-01) で発行・更新し、adapter へ証明書と鍵の組だけを渡す。
#
# 使い方: kohako-evenai-acme.sh init | loop
#   init: 初回は発行、以降は期限 30 日前から更新。使える組が無ければ失敗（adapter を起動させない）。
#   loop: 12 時間ごとに更新を試す（失敗しても今の組を使い続ける）。
#
# 守ること:
# - 証明書と鍵の組は「世代」ディレクトリに完成させてから、1 回の rename で current を切り替える。
#   lego の書き込み途中（証明書だけ新しく鍵が古い）で止まっても、current は前の完全な組を指したまま。
#   lego は使い捨ての作業場所（/tmp）に書き、exit 0（証明書・鍵・メタデータを書き終えた）のときだけ世代にする。
# - adapter に渡すのは証明書と鍵だけ（emptyDir）。ACME アカウント鍵と DNS 用 token は adapter から見えない。
#
# 状態（PVC /var/lib/acme）:
#   accounts/          lego の ACME アカウント（adapter には mount しない）
#   live/current       今の世代名（1 行）。rename で原子的に差し替える
#   live/<世代>/       <domain>.crt / <domain>.key（と issuer・json）
set -u
umask 077

STATE=/var/lib/acme
LIVE="$STATE/live"
WORK=/tmp/lego-work
OUT=/var/run/kohako-evenai-tls
D="$ACME_DOMAIN"

lego_cmd() {
  /lego --accept-tos --path "$WORK" --key-type ec256 --dns cloudflare \
    --dns.propagation-wait 90s --domains "$D" "$@"
}

# 今の世代のディレクトリ。完全な組が無ければ失敗。
current_dir() {
  g=$(cat "$LIVE/current" 2>/dev/null) || return 1
  [ -n "$g" ] && [ -s "$LIVE/$g/$D.crt" ] && [ -s "$LIVE/$g/$D.key" ] || return 1
  echo "$LIVE/$g"
}

prepare_work() {
  rm -rf "$WORK"
  mkdir -p "$WORK/certificates" "$STATE/accounts" "$LIVE" || return 1
  ln -s "$STATE/accounts" "$WORK/accounts"
}

# $1 の完成した組を新しい世代にして current を切り替え、古い世代を消す。
commit() {
  src=$1
  [ -s "$src/$D.crt" ] && [ -s "$src/$D.key" ] || return 1
  g="$(date +%s)-$$"
  rm -rf "$LIVE/.new-$g"
  mkdir "$LIVE/.new-$g" || return 1
  cp "$src/$D.crt" "$src/$D.key" "$LIVE/.new-$g/" || return 1
  for f in "$D.issuer.crt" "$D.json"; do
    [ -f "$src/$f" ] && cp "$src/$f" "$LIVE/.new-$g/"
  done
  sync
  mv "$LIVE/.new-$g" "$LIVE/$g" || return 1
  echo "$g" > "$LIVE/.current.new" || return 1
  sync
  mv -f "$LIVE/.current.new" "$LIVE/current" || return 1
  sync
  for old in "$LIVE"/* "$LIVE"/.new-*; do
    [ -d "$old" ] || continue
    [ "$old" = "$LIVE/$g" ] || rm -rf "$old"
  done
}

# 発行または更新。成功（更新不要を含む）なら 0。
obtain() {
  prepare_work || return 1
  if cur=$(current_dir); then
    # renew が読むのは証明書だけ。更新したときは証明書・鍵・メタデータを作業場所に書いてから exit 0 する。
    cp "$cur/$D.crt" "$WORK/certificates/" || return 1
    lego_cmd renew --days 30 "$@" || return 1
    cmp -s "$cur/$D.crt" "$WORK/certificates/$D.crt" && return 0
  else
    lego_cmd run || return 1
  fi
  commit "$WORK/certificates"
}

# adapter 用の emptyDir へ今の組を写す（各ファイルは rename で差し替え）。
# 2 つの rename の間に adapter が読み直すと組が合わないことがあるが、adapter は合わない組を適用せず前の組を使い続け、次の読み直しで揃う。
publish() {
  cur=$(current_dir) || return 1
  cp "$cur/$D.crt" "$OUT/.tls.crt.new" && cp "$cur/$D.key" "$OUT/.tls.key.new" || return 1
  mv -f "$OUT/.tls.crt.new" "$OUT/tls.crt" && mv -f "$OUT/.tls.key.new" "$OUT/tls.key"
}

case "${1:-}" in
  init)
    if ! obtain --no-random-sleep; then
      current_dir >/dev/null || { echo "acme: no usable certificate" >&2; exit 1; }
      echo "acme: renew failed; keep the current certificate" >&2
    fi
    publish || { echo "acme: publish failed" >&2; exit 1; }
    ;;
  loop)
    while :; do
      sleep 43200
      if obtain; then
        publish || echo "acme: publish failed; retry in 12h" >&2
      else
        echo "acme: renew failed; retry in 12h" >&2
      fi
    done
    ;;
  *)
    echo "usage: $0 init|loop" >&2
    exit 2
    ;;
esac
