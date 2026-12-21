#!/usr/bin/env bash
# Build a separate Go shared library. No gobind/libgojni JNI name collision.
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}"
dest=$1
[[ $dest == /* ]]
default_abis="armeabi-v7a arm64-v8a x86 x86_64"
ABIS=${DIRECT_CORE_ABIS:-"$default_abis"}
abi_list=()
read -r -a abi_list <<< "$ABIS" || true
if [[ ${#abi_list[@]} -eq 0 ]]; then
    echo "DIRECT_CORE_ABIS must list at least one ABI" >&2
    exit 1
fi
seen=" "
for abi in "${abi_list[@]}"; do
    case " armeabi-v7a arm64-v8a x86 x86_64 " in
        *" $abi "*) ;;
        *) echo "unsupported DIRECT_CORE_ABIS entry: $abi" >&2; exit 1 ;;
    esac
    case "$seen" in
        *" $abi "*) echo "duplicate DIRECT_CORE_ABIS entry: $abi" >&2; exit 1 ;;
    esac
    seen="$seen$abi "
done
tools=("$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin)
export CGO_ENABLED=1 GOOS=android GOWORK=off
for abi in "${abi_list[@]}"; do
    case "$abi" in
        armeabi-v7a) export GOARCH=arm GOARM=7; triple=armv7a-linux-androideabi ;;
        arm64-v8a) export GOARCH=arm64; triple=aarch64-linux-android ;;
        x86) export GOARCH=386; triple=i686-linux-android ;;
        x86_64) export GOARCH=amd64; triple=x86_64-linux-android ;;
    esac
    export CC="$tools/${triple}24-clang"
    so="$dest/$abi/libdcengine.so"
    mkdir -p "$dest/$abi"
    go build -mod=readonly -tags with_utls -buildmode=c-shared -trimpath \
        -ldflags '-s -w -extldflags=-Wl,-z,max-page-size=16384,-soname,libdcengine.so' \
        -o "$so" ./cmd/dcengine
    mv "$dest/$abi/libdcengine.h" "$dest/../$abi-dcengine.h"
    "$tools/llvm-nm" -D --defined-only "$so" | grep -E ' T DCEStart$'
    "$tools/llvm-nm" -D --defined-only "$so" | grep -E ' T DCEStop$'
    "$tools/llvm-nm" -D --defined-only "$so" | grep -E ' T DCEGetDiagnostics$'
    "$tools/llvm-nm" -D --defined-only "$so" | grep -E ' T DCESetDiagnosticsEnabled$'
    "$tools/llvm-nm" -D --defined-only "$so" | grep -E ' T DCEPreflight$'
    "$tools/llvm-nm" -D --defined-only "$so" | grep -E ' T DCEExplain$'
    "$tools/llvm-readelf" -l "$so" | awk '$1=="LOAD"{n++; if ($NF!="0x4000" && $NF!="0x10000") exit 1} END{if (!n) exit 1}'
    file "$so"
done
