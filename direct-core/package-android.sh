#!/usr/bin/env bash
# Standalone AAR for an opt-in consumer. The existing app is untouched.
set -euo pipefail
cd "$(dirname "$0")"
base=$PWD
src=${HEV_SRC:-"$base/../hev-socks5-tunnel"}
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}"
: "${ANDROID_JAR:?set ANDROID_JAR to the compile SDK android.jar}"
: "${OUTPUT_DIR:?set OUTPUT_DIR to an absolute destination}"
artifact=direct-core.aar
if [[ ${WITH_ENGINE:-0} == 1 ]]; then artifact=direct-engine.aar; fi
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
ABIS="${abi_list[*]}"
[[ "$OUTPUT_DIR" == /* && ! -e "$OUTPUT_DIR/$artifact" ]]
test "$(git -C "$src" rev-parse HEAD)" = 74a76b9eca60f34b72f333f8664d353a0c9adf20
git -C "$src" diff --quiet HEAD --
test -z "$(git -C "$src" submodule status --recursive | grep -E '^[-+U]' || true)"
test -f "$src/third-part/lwip/src/core/udp.c"
tmp=$(mktemp -d "${TMPDIR:-/tmp}/direct-aar.XXXXXX")
echo "Building in $tmp"
mkdir -p "$tmp/aar" "$tmp/classes" "$OUTPUT_DIR"
javac --release 11 -cp "$ANDROID_JAR" -d "$tmp/classes" native/android/com/v2ray/ang/directcore/*.java
jar cf "$tmp/aar/classes.jar" -C "$tmp/classes" .
printf '%s\n' '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.v2ray.ang.directcore"><uses-sdk android:minSdkVersion="24"/></manifest>' > "$tmp/aar/AndroidManifest.xml"
echo '-keep class com.v2ray.ang.directcore.DirectCore { *; }' > "$tmp/aar/proguard.txt"
HEV_SRC="$src" DIRECT_CORE_OUT="$tmp/native" DIRECT_CORE_ABIS="$ABIS" \
    sh native/scripts/build-android.sh > "$tmp/ndk.log" || { tail -30 "$tmp/ndk.log"; exit 1; }
cp -R "$tmp/native/libs" "$tmp/aar/jni"
if [[ ${WITH_ENGINE:-0} == 1 ]]; then
    DIRECT_CORE_ABIS="$ABIS" bash engine/android.sh "$tmp/aar/jni"
fi
cd "$tmp"
expected_abis=$(printf '%s\n' "${abi_list[@]}" | LC_ALL=C sort)
actual_abis=$(find aar/jni -mindepth 1 -maxdepth 1 -type d -exec basename {} \; | LC_ALL=C sort)
if [[ "$expected_abis" != "$actual_abis" ]]; then
    echo "built ABI directories do not match DIRECT_CORE_ABIS" >&2
    exit 1
fi
for abi in "${abi_list[@]}"; do
    so="aar/jni/$abi/libdirectcore.so"
    file "$so"
    "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/llvm-nm -D "$so" | grep ' T JNI_OnLoad$'
done
(cd aar && jar cf "$OUTPUT_DIR/$artifact" .)
echo "$OUTPUT_DIR/$artifact"
