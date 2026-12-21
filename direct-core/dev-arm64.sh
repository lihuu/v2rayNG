#!/usr/bin/env bash
# Fast local arm64-v8a development build for the standalone directtest package.
# Reuses a separate single-ABI AAR while only native/Go/Java direct-core inputs
# are unchanged. Never touches V2rayNG/app/libs/direct-engine.aar.
set -euo pipefail
base=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$base/.." && pwd)

default_jdk="$HOME/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home"
java_major() {
    "$1/bin/java" -version 2>&1 | sed -n 's/.*version "\([^"]*\)".*/\1/p' | cut -d. -f1
}
if [[ -z "${JAVA_HOME:-}" || ! -x "$JAVA_HOME/bin/java" || "$(java_major "$JAVA_HOME")" != 21 ]]; then
    if [[ -x "$default_jdk/bin/java" ]]; then
        export JAVA_HOME="$default_jdk"
    else
        echo "JDK 21 is required (set JAVA_HOME)" >&2
        exit 1
    fi
fi
export PATH="$JAVA_HOME/bin:$PATH"

export ANDROID_HOME=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-"$HOME/Library/Android/sdk"}}
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_NDK_HOME=${ANDROID_NDK_HOME:-"$ANDROID_HOME/ndk/27.0.12077973"}
export ANDROID_JAR=${ANDROID_JAR:-"$ANDROID_HOME/platforms/android-37.1/android.jar"}
export GOPROXY=off
export GOSUMDB=off
if [[ ! -d "$ANDROID_NDK_HOME" ]]; then
    echo "Android NDK not found: $ANDROID_NDK_HOME" >&2
    exit 1
fi
if [[ ! -f "$ANDROID_JAR" ]]; then
    echo "Android platform jar not found: $ANDROID_JAR" >&2
    exit 1
fi

if [[ -z "${HEV_SRC:-}" ]]; then
    cached_hev="$HOME/git/v2rayNG/.worktrees/codex-android-policy-247/hev-socks5-tunnel"
    if [[ -d "$cached_hev/src" ]]; then
        HEV_SRC="$cached_hev"
    else
        HEV_SRC="$repo/hev-socks5-tunnel"
    fi
fi
export HEV_SRC

if command -v shasum >/dev/null 2>&1; then
    hash_cmd=shasum
    hash_args=(-a 256)
else
    hash_cmd=sha256sum
    hash_args=()
fi

dev_dir="$base/native/build/dev/arm64-v8a"
aar="$dev_dir/direct-engine.aar"
stamp="$dev_dir/inputs.sha256"

compute_fingerprint() {
    (
        cd "$repo"
        printf 'abi=arm64-v8a\n'
        printf 'hev=%s\n' "$(git -C "$HEV_SRC" rev-parse HEAD)"
        {
            find direct-core/native/src direct-core/native/android direct-core/native/patches direct-core/engine \
                -type f ! -name '*_test.go' ! -name '*.md' ! -path '*/build/*' -print
            printf '%s\n' \
                direct-core/native/scripts/build-android.sh \
                direct-core/engine/android.sh \
                direct-core/package-android.sh \
                direct-core/dev-arm64.sh
        } | LC_ALL=C sort -u | while IFS= read -r f; do
            printf 'file=%s\n' "$f"
            "$hash_cmd" "${hash_args[@]}" "$f" | awk '{print $1}'
        done
    ) | "$hash_cmd" "${hash_args[@]}" | awk '{print $1}'
}

fingerprint=$(compute_fingerprint)
start=$SECONDS
if [[ ${FORCE_DEV_AAR:-0} == 1 || ! -f "$aar" || "$(cat "$stamp" 2>/dev/null || true)" != "$fingerprint" ]]; then
    echo "[dev-arm64] direct-core native/Go/Java inputs changed: rebuilding arm64 AAR"
    aar_start=$SECONDS
    tmp_out=$(mktemp -d "${TMPDIR:-/tmp}/direct-dev-aar.XXXXXX")
    trap 'rm -rf "$tmp_out"' EXIT
    (
        cd "$base"
        HEV_SRC="$HEV_SRC" OUTPUT_DIR="$tmp_out" DIRECT_CORE_ABIS="arm64-v8a" WITH_ENGINE=1 \
            ANDROID_NDK_HOME="$ANDROID_NDK_HOME" ANDROID_JAR="$ANDROID_JAR" \
            bash ./package-android.sh
    )
    mkdir -p "$dev_dir"
    cp "$tmp_out/direct-engine.aar" "$aar.tmp.$$"
    mv "$aar.tmp.$$" "$aar"
    printf '%s\n' "$fingerprint" > "$stamp"
    rm -rf "$tmp_out"
    trap - EXIT
    echo "[dev-arm64] AAR ready in $((SECONDS - aar_start))s: $aar"
else
    echo "[dev-arm64] reusing AAR (app code/native unchanged): $aar"
fi

if [[ $# -eq 0 ]]; then
    set -- :app:assemblePlaystoreDebug
fi
echo "[dev-arm64] gradle --offline --no-daemon $*"
gradle_start=$SECONDS
(
    cd "$repo/V2rayNG"
    ./gradlew --offline --no-daemon --console=plain \
        -PDIRECT_CORE_TEST_BUILD=true \
        -PABI_FILTERS=arm64-v8a \
        -PNDK_VERSION="$(basename "$ANDROID_NDK_HOME")" \
        -PDIRECT_CORE_AAR="$aar" \
        "$@"
)
echo "[dev-arm64] gradle finished in $((SECONDS - gradle_start))s; total $((SECONDS - start))s"
