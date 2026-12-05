#!/bin/sh
# BOXP-1040 (CD-05): kohako-evenai の証明書を lego (DNS-01) で発行・更新し、adapter へ証明書と鍵の組だけを渡す。
#
# 使い方: kohako-evenai-acme.sh init | loop
#   init: 初回は発行、以降は期限 30 日前から更新。使える組が無ければ失敗（adapter を起動させない）。
#   loop: 12 時間ごとに更新を試す（失敗しても今の組を使い続ける）。
#
# 守ること（どこで止まっても、次の起動で使える状態だけが残る）:
# - lego は使い捨ての作業場所（/tmp、毎回消してから作る）にだけ書く。PVC へ直接書かせない。
# - ACME アカウントと、証明書と鍵の組は、それぞれ「世代」ディレクトリに完成させてから
#   1 回の rename でポインタ（current）を切り替える。書き込み途中で止まっても current は前の完全な世代を指す。
#   - 証明書の組: lego が exit 0（証明書・鍵・メタデータを書き終えた）のときだけ世代にする。
#   - アカウント: lego の終了後、全ファイルが書き終わっている（空でない・JSON は最上位の { が閉じてその後に何も無い・
#     鍵は END 行が完全）ときだけ世代にする。途中まで書かれた JSON（内側の } で切れたものを含む）は世代にしない。
#     発行が失敗しても登録済みアカウントは残し、再起動のたびに新規登録しない。
# - 処理の選び方（fail-closed）: renew は「完全なアカウント世代」と「完全な証明書世代」の両方が揃うときだけ。
#   どちらかが欠ける・壊れている状態（アカウント確定だけ失敗した、ディスク上で壊れた等）は全て run（必要なら
#   新規登録して発行し直す）にする。登録の無い renew は lego が必ず失敗するので、その分岐に入らないようにする。
# - 証明書の組は、それを更新できるアカウントが PVC に確定してからだけ確定する（アカウント確定が失敗したら、
#   lego が証明書を取れていても今回は失敗扱いにして証明書を確定しない）。
# - adapter に渡すのは証明書と鍵を 1 つにした tls.pem（emptyDir）。1 回の rename で差し替えるので、
#   どこで止まっても tls.pem は常に一致する組。ACME アカウント鍵と DNS 用 token は adapter から見えない。
#
# 状態（PVC /var/lib/acme）:
#   acct/current     今のアカウント世代名（1 行）。acct/<世代>/ は lego の accounts/ の中身
#   live/current     今の証明書世代名（1 行）。live/<世代>/ は <domain>.crt / <domain>.key（と issuer・json）
set -u
umask 077

STATE=/var/lib/acme
LIVE="$STATE/live"
ACCT="$STATE/acct"
WORK=/tmp/lego-work
OUT=/var/run/kohako-evenai-tls
D="$ACME_DOMAIN"

lego_cmd() {
  /lego --accept-tos --path "$WORK" --key-type ec256 --dns cloudflare \
    --dns.propagation-wait 90s --domains "$D" "$@"
}

# $1（live か acct）の今の世代のディレクトリ。無ければ失敗。
gen_dir() {
  g=$(cat "$1/current" 2>/dev/null) || return 1
  [ -n "$g" ] && [ -d "$1/$g" ] || return 1
  echo "$1/$g"
}

# 今の証明書世代のディレクトリ。完全な組が無ければ失敗。
current_dir() {
  c=$(gen_dir "$LIVE") || return 1
  [ -s "$c/$D.crt" ] && [ -s "$c/$D.key" ] || return 1
  echo "$c"
}

# $1（live か acct）に $2 の中身を新しい世代として置き、current を rename で切り替えて古い世代を消す。
commit_gen() {
  base=$1 src=$2
  g="$(date +%s)-$$"
  mkdir -p "$base" || return 1
  rm -rf "$base/.new-$g"
  cp -R "$src" "$base/.new-$g" || return 1
  sync
  mv "$base/.new-$g" "$base/$g" || return 1
  echo "$g" > "$base/.current.new" || return 1
  sync
  mv -f "$base/.current.new" "$base/current" || return 1
  sync
  for old in "$base"/* "$base"/.new-*; do
    [ -d "$old" ] || continue
    [ "$old" = "$base/$g" ] || rm -rf "$old"
  done
}

# JSON ファイル $1 が書き終わった 1 つのオブジェクトか。文字列（エスケープ含む）の外の括弧を数え、
# 最上位の { がちょうどファイル末尾（空白を除く）で閉じるときだけ成功。書き込みが途中で切れたもの
# （どこで切れても、内側の } で終わっていても）は深さが 0 に戻らないので失敗する。
json_complete() {
  awk '
    BEGIN { d = 0; s = 0; e = 0; seen = 0; done = 0; bad = 0 }
    {
      n = length($0)
      for (i = 1; i <= n; i++) {
        c = substr($0, i, 1)
        if (done) { if (c !~ /[ \t\r]/) bad = 1; continue }
        if (!seen) { if (c == "{") { seen = 1; d = 1 } else if (c !~ /[ \t\r]/) bad = 1; continue }
        if (s) { if (e) e = 0; else if (c == "\\") e = 1; else if (c == "\"") s = 0; continue }
        if (c == "\"") s = 1
        else if (c == "{" || c == "[") d++
        else if (c == "}" || c == "]") { d--; if (d == 0) done = 1 }
      }
    }
    END { exit !(seen && done && !bad) }
  ' "$1"
}

# lego が書いたアカウントが書き終わっているか（途中で殺されたものは世代にしない）。
account_complete() {
  n=0
  for f in $(find "$1" -type f); do
    n=$((n + 1))
    [ -s "$f" ] || return 1
    case "$f" in
      *.json) json_complete "$f" || return 1 ;;
      *.key) grep -Eq -- '^-----END [A-Z0-9 ]+-----' "$f" || return 1 ;;
    esac
  done
  [ "$n" -gt 0 ]
}

# 今のアカウント世代が完全なら、そのディレクトリ。無い・壊れていれば失敗。
account_dir() {
  a=$(gen_dir "$ACCT") || return 1
  account_complete "$a" || return 1
  echo "$a"
}

prepare_work() {
  rm -rf "$WORK"
  mkdir -p "$WORK/certificates" "$LIVE" "$ACCT" || return 1
  if a=$(account_dir); then
    cp -R "$a" "$WORK/accounts" || return 1
  else
    mkdir "$WORK/accounts" || return 1
  fi
}

# 作業場所のアカウントを PVC に確定する。成功（今の世代と同じで確定不要を含む）なら 0。
# 書き終わっていない・確定に失敗したら 1（呼び出し側はこのとき証明書を確定しない）。
save_account() {
  [ -d "$WORK/accounts" ] && account_complete "$WORK/accounts" || { echo "acme: account incomplete" >&2; return 1; }
  if a=$(account_dir) && diff -r "$a" "$WORK/accounts" >/dev/null 2>&1; then
    return 0
  fi
  commit_gen "$ACCT" "$WORK/accounts" || { echo "acme: account save failed" >&2; return 1; }
}

# 発行または更新。成功（更新不要を含む）なら 0。
obtain() {
  prepare_work || return 1
  if account_dir >/dev/null && cur=$(current_dir); then
    # renew が読むのは証明書だけ。更新したときは証明書・鍵・メタデータを作業場所に書いてから exit 0 する。
    cp "$cur/$D.crt" "$WORK/certificates/" || return 1
    lego_cmd renew --days 30 "$@"
    rc=$?
    [ "$rc" -eq 0 ] || return 1
    save_account || return 1
    cmp -s "$cur/$D.crt" "$WORK/certificates/$D.crt" && return 0
  else
    # アカウントか証明書が無い・壊れている。登録が要れば lego が登録してから発行する。
    lego_cmd run
    rc=$?
    # 発行が失敗しても、登録まで済んだアカウントは残す（次回に新規登録を繰り返さない）。
    if [ "$rc" -ne 0 ]; then
      [ -d "$WORK/accounts" ] && account_complete "$WORK/accounts" && save_account
      return 1
    fi
    save_account || return 1
  fi
  [ -s "$WORK/certificates/$D.crt" ] && [ -s "$WORK/certificates/$D.key" ] || return 1
  mkdir "$WORK/pair" || return 1
  for f in "$D.crt" "$D.key" "$D.issuer.crt" "$D.json"; do
    [ -f "$WORK/certificates/$f" ] && { cp "$WORK/certificates/$f" "$WORK/pair/" || return 1; }
  done
  commit_gen "$LIVE" "$WORK/pair"
}

# adapter 用の emptyDir へ今の組を 1 ファイル（証明書チェーン＋鍵）にして写し、1 回の rename で差し替える。
publish() {
  cur=$(current_dir) || return 1
  cat "$cur/$D.crt" "$cur/$D.key" > "$OUT/.tls.pem.new" || return 1
  mv -f "$OUT/.tls.pem.new" "$OUT/tls.pem"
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
