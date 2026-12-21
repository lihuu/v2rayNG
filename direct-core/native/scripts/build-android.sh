#!/bin/sh
set -eu

NATIVE_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
REPO_ROOT=$(CDPATH= cd -- "$NATIVE_DIR/../.." && pwd)
HEV_SRC=${HEV_SRC:-"$REPO_ROOT/hev-socks5-tunnel"}
HEV_REV=74a76b9eca60f34b72f333f8664d353a0c9adf20
NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-"$HOME/Library/Android/sdk/ndk/27.0.12077973"}}
ABIS=${DIRECT_CORE_ABIS:-"armeabi-v7a arm64-v8a x86 x86_64"}
OUT_DIR=${DIRECT_CORE_OUT:-"$NATIVE_DIR/build/android"}
APP_PLATFORM=${APP_PLATFORM:-android-24}

if [ -z "$ABIS" ]; then
    echo "DIRECT_CORE_ABIS must list at least one ABI" >&2
    exit 1
fi
seen=""
for abi in $ABIS; do
    case " armeabi-v7a arm64-v8a x86 x86_64 " in
        *" $abi "*) ;;
        *) echo "unsupported DIRECT_CORE_ABIS entry: $abi" >&2; exit 1 ;;
    esac
    case " $seen " in
        *" $abi "*) echo "duplicate DIRECT_CORE_ABIS entry: $abi" >&2; exit 1 ;;
    esac
    seen="$seen $abi"
done

if [ ! -d "$NDK" ]; then
    echo "Android NDK not found: $NDK (set ANDROID_NDK_HOME)" >&2
    exit 1
fi
if [ ! -d "$HEV_SRC/src" ]; then
    echo "HEV_SRC is not a hev-socks5-tunnel checkout: $HEV_SRC" >&2
    exit 1
fi
if [ -e "$HEV_SRC/.git" ]; then
    got=$(git -C "$HEV_SRC" rev-parse HEAD 2>/dev/null || true)
    if [ -n "$got" ] && [ "$got" != "$HEV_REV" ]; then
        echo "HEV revision mismatch: got $got, expected $HEV_REV" >&2
        exit 1
    fi
fi

TMPROOT=${DIRECT_CORE_TMP:-/private/tmp}
[ -d "$TMPROOT" ] || TMPROOT=/tmp
TMP=$(mktemp -d "$TMPROOT/direct-core-android.XXXXXX")
echo "Temporary build: $TMP"

mkdir -p "$TMP/jni"
mkdir -p "$TMP/hev"
cp -R "$HEV_SRC/src" "$HEV_SRC/third-part" "$HEV_SRC/Makefile" "$HEV_SRC/build.mk" "$TMP/hev/"
patch -d "$TMP/hev" -p1 --batch --forward < "$NATIVE_DIR/patches/hev-direct.patch"

# Keep the temp HEV tree self-contained for ndk-build's relative source paths.
cp "$NATIVE_DIR/src"/direct_*.c "$TMP/hev/src/"
cp "$NATIVE_DIR/src"/direct_*.h "$TMP/hev/src/"

cat >"$TMP/jni/Android.mk" <<MK
TOP_PATH := \$(call my-dir)/../hev
REV_ID := $HEV_REV

ifeq (\$(filter \$(modules-get-list),yaml),)
    include \$(TOP_PATH)/third-part/yaml/Android.mk
endif
ifeq (\$(filter \$(modules-get-list),lwip),)
    include \$(TOP_PATH)/third-part/lwip/Android.mk
endif
ifeq (\$(filter \$(modules-get-list),hev-task-system),)
    ENABLE_MEMALLOC_SLICE := 0
    include \$(TOP_PATH)/third-part/hev-task-system/Android.mk
endif

LOCAL_PATH := \$(TOP_PATH)
SRCDIR := \$(LOCAL_PATH)/src
include \$(LOCAL_PATH)/build.mk
HEV_SRCS := \$(filter-out src/hev-jni.c,\$(patsubst \$(SRCDIR)/%,src/%,\$(SRCFILES)))

include \$(CLEAR_VARS)
LOCAL_MODULE := directcore
LOCAL_SRC_FILES := \$(HEV_SRCS)
LOCAL_C_INCLUDES := \\
    \$(LOCAL_PATH)/src \\
    \$(LOCAL_PATH)/src/misc \\
    \$(LOCAL_PATH)/src/core/include \\
    \$(LOCAL_PATH)/third-part/yaml/include \\
    \$(LOCAL_PATH)/third-part/lwip/src/include \\
    \$(LOCAL_PATH)/third-part/lwip/src/ports/include \\
    \$(LOCAL_PATH)/third-part/hev-task-system/include
LOCAL_CFLAGS += -DFD_SET_DEFINED -DSOCKLEN_T_DEFINED -DENABLE_LIBRARY
LOCAL_CFLAGS += -fno-stack-clash-protection \$(VERSION_CFLAGS)
ifeq (\$(TARGET_ARCH_ABI),armeabi-v7a)
LOCAL_CFLAGS += -mfpu=neon
endif
LOCAL_STATIC_LIBRARIES := yaml lwip hev-task-system
LOCAL_LDLIBS += -ldl
LOCAL_LDFLAGS += -Wl,-z,max-page-size=16384
LOCAL_LDFLAGS += -Wl,-z,common-page-size=16384
include \$(BUILD_SHARED_LIBRARY)
MK

test ! -e "$OUT_DIR/libs" || { echo "Choose a fresh DIRECT_CORE_OUT" >&2; exit 1; }
mkdir -p "$OUT_DIR"
"$NDK/ndk-build" -j4 \
    NDK_PROJECT_PATH="$TMP" \
    APP_BUILD_SCRIPT="$TMP/jni/Android.mk" \
    APP_ABI="$ABIS" \
    APP_PLATFORM="$APP_PLATFORM" \
    NDK_LIBS_OUT="$OUT_DIR/libs" \
    NDK_OUT="$TMP/obj" \
    "APP_CFLAGS=-O3" \
    "APP_LDFLAGS=-Wl,--build-id=none -Wl,--hash-style=gnu"

PREBUILT=$(find "$NDK/toolchains/llvm/prebuilt" -maxdepth 1 -mindepth 1 -type d | head -n 1)
NM="$PREBUILT/bin/llvm-nm"
if [ ! -x "$NM" ]; then
    NM=nm
fi
for abi in $ABIS; do
    so="$OUT_DIR/libs/$abi/libdirectcore.so"
    if [ ! -f "$so" ]; then
        echo "missing output: $so" >&2
        exit 1
    fi
    if ! "$NM" -D --defined-only "$so" | grep -q 'JNI_OnLoad'; then
        echo "JNI_OnLoad missing in $so" >&2
        exit 1
    fi
    if ! strings "$so" | grep -q 'com/v2ray/ang/directcore/DirectCore'; then
        echo "JNI class name missing in $so" >&2
        exit 1
    fi
    file "$so"
done
echo "android build passed: $OUT_DIR/libs"
