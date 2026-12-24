#!/bin/bash
# oneshot/OkaeriUpload.cs の AgreeWatch（同意の登録が失敗した理由の分類）の試験（BOXP-1409 TD-04）。
# 本番と同じイメージの中で流す: リポジトリを /r、公式の com.vrchat.base 3.10.7 を開いた物を /sdk に置いて bash /r/tests/vrchat-unity/okaeri-agree-test.sh
set -eu
R="$(cd "$(dirname "$0")/../.." && pwd)"; SDK="${SDK_BASE:-/sdk}"; D=/opt/unity/Editor/Data; M=$D/MonoBleedingEdge; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
{ echo 'using System; using System.Collections.Generic; using System.Linq; using System.Text.RegularExpressions; using VRC.Core;'; sed -n '/^public class AgreeWatch/,$p' "$R/argoproj/vrchat-unity/oneshot/OkaeriUpload.cs"; } > "$T/w.cs"
cp "$SDK/Runtime/VRCSDK/Plugins/VRCCore-Editor.dll" "$D/Managed/UnityEngine/UnityEngine.CoreModule.dll" "$T/"
F=$(ls "$M"/lib/mono/unityjit-linux/Facades/netstandard.dll "$M"/lib/mono/4.5/Facades/netstandard.dll 2>/dev/null | head -n1)
"$M/bin-linux64/mono" "$M/lib/mono/4.5/csc.exe" -nologo -langversion:9.0 -nowarn:1701,1702 -r:"$F" -r:System.Net.Http.dll -r:"$T/VRCCore-Editor.dll" -r:"$T/UnityEngine.CoreModule.dll" -out:"$T/t.exe" "$T/w.cs" "$R/tests/vrchat-unity/okaeri-agree-test.cs"
LC_ALL=C.UTF-8 "$M/bin-linux64/mono" "$T/t.exe"
