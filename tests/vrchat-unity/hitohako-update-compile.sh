#!/bin/bash
# HitohakoUpdate.cs（BOXP-1489）と HitohakoLine.cs（BOXP-1493）の型の検査。Unity は起動しない。本番と同じイメージの中で流す: 公式 SDK 3.10.1 を組み立てた物を /t/out、SDK の DLL を /t/Packages に置いて bash hitohako-update-compile.sh
set -eu; shopt -s nullglob globstar
R="$(cd "$(dirname "$0")/../.." && pwd)"; D=/opt/unity/Editor/Data; P="${SDK_PACKAGES:-/t/Packages}"; O="${SDK_OUT:-/t/out}"; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT; A=()
for f in $D/UnityReferenceAssemblies/unity-4.8-api/*.dll $D/UnityReferenceAssemblies/unity-4.8-api/Facades/*.dll $D/Managed/UnityEngine/*.dll; do A+=("-r:$f"); done
for f in "$P"/com.vrchat.base/**/*.dll "$P"/com.vrchat.avatars/**/*.dll; do case "$f" in *Standalone*|*/Windows/*|*ShaderCompiler*|*/Integrations/*) ;; *) A+=("-r:$f") ;; esac; done
for f in VRC.SDKBase.Src VRC.SDKBase.Editor VRC.SDK3A.Editor VRC.SDKBase.Editor.BuildPipeline UnityEngine.UI UniTask; do A+=("-r:$O/$f.dll"); done
"$D/NetCoreRuntime/dotnet" exec "$D/DotNetSdkRoslyn/csc.dll" -nologo -noconfig -nostdlib+ -target:library -langversion:latest -nowarn:0436,1701,1702 "-define:UNITY_EDITOR;UNITY_2022_3_OR_NEWER;VRC_SDK_VRCSDK3" "-out:$T/u.dll" "${A[@]}" -r:$D/Managed/Newtonsoft.Json.dll "$R/scripts/vrchat-unity/hitohako-update/HitohakoUpdate.cs" "$R/scripts/vrchat-unity/hitohako-update/HitohakoLine.cs"
echo "all ok 型の検査"
