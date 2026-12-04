#!/bin/bash
# BOXP-920 CD-10（gpu-trial-spec.md §6.3）: 隔離 Unity（golyat-3）の init。Pod の起動ごとに動き、次だけをする。
# - home の PVC に machine-id が無ければ 1 回だけ作る（本番と同じ。Unity のライセンスが作り直しで外れないように）。
# - ~/Unity/Hub/Editor/2022.3.22f1 → /opt/unity のリンク（Hub が Editor を見つけられるように）。
# - 公開サンプルだけの試験プロジェクト /work/TrialProject を 1 回だけ作る（既にあれば触らない）。
#   VRChat 公式 VPM の公開 zip 3 つを sdk-probe と同じ sha256 で照合し、1 つでも合わなければ置かない。
#   作業場所 /work/.trial-staging で組み立ててから mv するので、途中で止まっても作りかけは置かれない。
# 購入素材・現用プロジェクト・資格情報は扱わない。結果は終了メッセージ（kubectl get pod で読める）に 1 行ずつ。
# 失敗しても 0 で終わる（Hub と noVNC は出し、本人と runner が終了メッセージで理由を読めるように）。
set -u
WORK="${TRIAL_WORK:-/work}"
H="${TRIAL_HOME:-/home/unity}"
TERM_LOG="${TRIAL_TERM:-/dev/termination-log}"
OPT_UNITY="${TRIAL_OPT_UNITY:-/opt/unity}"
EDITOR_VERSION=2022.3.22f1
PROJECT="$WORK/TrialProject"
STAGING="$WORK/.trial-staging"
DEFAULT_PKGS="com.vrchat.base|https://github.com/vrchat/packages/releases/download/3.10.1/com.vrchat.base-3.10.1.zip|6a7d690a7acd1806bf6b781849fac635e221e67dc5f58dc047f6dee8865bd826
com.vrchat.avatars|https://github.com/vrchat/packages/releases/download/3.10.1/com.vrchat.avatars-3.10.1.zip|073ed849da55b4f70142a8d1701e4b67197e92ecde283256daa6c997a875bc51
com.vrchat.core.vpm-resolver|https://github.com/vrchat/packages/releases/download/resolvers/com.vrchat.core.vpm-resolver-0.1.29.zip|81d3ab96bfa4f7a8efd6699f51400ae69a1dea56cddbe623d3e28500f075bcb9"
PKGS="${TRIAL_PKGS:-$DEFAULT_PKGS}"

: > "$TERM_LOG" 2>/dev/null || TERM_LOG=/dev/null
say() { echo "$1" | cut -c1-200 | tee -a "$TERM_LOG"; }

# machine-id
mkdir -p "$H/.vrchat-unity"
f="$H/.vrchat-unity/machine-id"
mid=kept
if ! grep -Eq '^[0-9a-f]{32}$' "$f" 2>/dev/null; then
  rm -f "$f"
  tr -d '-' < /proc/sys/kernel/random/uuid > "$f"
  mid=created
fi
chmod 0444 "$f"
say "machine-id: $mid sha256:$(sha256sum < "$f" | cut -c1-12)"

# Hub から Editor を見つけるリンク
if mkdir -p "$H/Unity/Hub/Editor" && ln -sfn "$OPT_UNITY" "$H/Unity/Hub/Editor/$EDITOR_VERSION"; then
  say "editor-link: ok"
else
  say "editor-link: failed"
fi

# 試験プロジェクト
if [ -f "$PROJECT/ProjectSettings/ProjectVersion.txt" ]; then
  say "trial-project: kept"
  exit 0
fi
fail() { rm -rf "$STAGING"; say "trial-project: failed:$1"; exit 0; }
rm -rf "$STAGING"
mkdir -p "$STAGING/ProjectSettings" "$STAGING/Packages" "$STAGING/Assets" "$STAGING/.dl" || fail "mkdir"
printf 'm_EditorVersion: %s\n' "$EDITOR_VERSION" \
  > "$STAGING/ProjectSettings/ProjectVersion.txt" || fail "write ProjectVersion"
# ugui と Unity 2022.3 の 3D テンプレートと同じ組み込みモジュール 31 個すべて（仕様 §6.3）。
# SDK は UnityWebRequestTexture・ImageConversion などを直接使うので、1 つでも欠けると SDK がコンパイルできない。
cat > "$STAGING/Packages/manifest.json" <<'J' || fail "write manifest"
{
  "dependencies": {
    "com.unity.ugui": "1.0.0",
    "com.unity.modules.ai": "1.0.0",
    "com.unity.modules.androidjni": "1.0.0",
    "com.unity.modules.animation": "1.0.0",
    "com.unity.modules.assetbundle": "1.0.0",
    "com.unity.modules.audio": "1.0.0",
    "com.unity.modules.cloth": "1.0.0",
    "com.unity.modules.director": "1.0.0",
    "com.unity.modules.imageconversion": "1.0.0",
    "com.unity.modules.imgui": "1.0.0",
    "com.unity.modules.jsonserialize": "1.0.0",
    "com.unity.modules.particlesystem": "1.0.0",
    "com.unity.modules.physics": "1.0.0",
    "com.unity.modules.physics2d": "1.0.0",
    "com.unity.modules.screencapture": "1.0.0",
    "com.unity.modules.terrain": "1.0.0",
    "com.unity.modules.terrainphysics": "1.0.0",
    "com.unity.modules.tilemap": "1.0.0",
    "com.unity.modules.ui": "1.0.0",
    "com.unity.modules.uielements": "1.0.0",
    "com.unity.modules.umbra": "1.0.0",
    "com.unity.modules.unityanalytics": "1.0.0",
    "com.unity.modules.unitywebrequest": "1.0.0",
    "com.unity.modules.unitywebrequestassetbundle": "1.0.0",
    "com.unity.modules.unitywebrequestaudio": "1.0.0",
    "com.unity.modules.unitywebrequesttexture": "1.0.0",
    "com.unity.modules.unitywebrequestwww": "1.0.0",
    "com.unity.modules.vehicles": "1.0.0",
    "com.unity.modules.video": "1.0.0",
    "com.unity.modules.vr": "1.0.0",
    "com.unity.modules.wind": "1.0.0",
    "com.unity.modules.xr": "1.0.0"
  }
}
J
while IFS='|' read -r name url sum; do
  [ -n "$name" ] || continue
  z="$STAGING/.dl/$name.zip"
  if ! curl -fsSL --retry 3 --max-time 600 -A "vrchat-unity-gpu-trial/1.0" -o "$z" "$url"; then
    say "package: $name download failed"; fail "download $name"
  fi
  if [ "$(sha256sum < "$z" | cut -d' ' -f1)" != "$sum" ]; then
    say "package: $name sha256 mismatch"; fail "sha256 $name"
  fi
  mkdir -p "$STAGING/Packages/$name" && unzip -q "$z" -d "$STAGING/Packages/$name" || fail "unzip $name"
  say "package: $name sha256 ok"
done <<< "$PKGS"
rm -rf "$STAGING/.dl"
cat > "$STAGING/Packages/vpm-manifest.json" <<'J' || fail "write vpm-manifest"
{
  "dependencies": {
    "com.vrchat.base": { "version": "3.10.1" },
    "com.vrchat.avatars": { "version": "3.10.1" },
    "com.vrchat.core.vpm-resolver": { "version": "0.1.29" }
  },
  "locked": {
    "com.vrchat.base": { "version": "3.10.1", "dependencies": {} },
    "com.vrchat.avatars": { "version": "3.10.1", "dependencies": { "com.vrchat.base": "3.10.1" } },
    "com.vrchat.core.vpm-resolver": { "version": "0.1.29", "dependencies": {} }
  }
}
J
mv -T "$STAGING" "$PROJECT" || fail "mv"
say "trial-project: created"
