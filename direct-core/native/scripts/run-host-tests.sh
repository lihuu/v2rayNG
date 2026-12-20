#!/bin/sh
set -eu

NATIVE_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
REPO_ROOT=$(CDPATH= cd -- "$NATIVE_DIR/../.." && pwd)
HEV_SRC=${HEV_SRC:-"$REPO_ROOT/hev-socks5-tunnel"}
HEV_REV=74a76b9eca60f34b72f333f8664d353a0c9adf20
CC=${CC:-cc}
AR=${AR:-ar}

if [ "$(uname -s)" = "Darwin" ] && [ -x /usr/bin/ar ]; then
    AR=/usr/bin/ar
fi

if [ ! -d "$HEV_SRC/src" ]; then
    echo "HEV_SRC is not a hev-socks5-tunnel checkout: $HEV_SRC" >&2
    echo "Set HEV_SRC to the fixed HEV checkout (gitlink $HEV_REV)." >&2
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
TMP=$(mktemp -d "$TMPROOT/direct-core-host.XXXXXX")
echo "Temporary build: $TMP"

mkdir -p "$TMP/hev"
cp -R "$HEV_SRC/src" "$HEV_SRC/third-part" "$HEV_SRC/Makefile" "$HEV_SRC/build.mk" "$TMP/hev/"
patch -d "$TMP/hev" -p1 --batch --forward < "$NATIVE_DIR/patches/hev-direct.patch"

make -C "$TMP/hev" -j4 static CC="$CC" AR="$AR" \
    CFLAGS="-DDIRECT_LOOPBACK_TEST -I$NATIVE_DIR/src" REV_ID="$HEV_REV" >"$TMP/hev-make.log" 2>&1 || {
    cat "$TMP/hev-make.log" >&2
    exit 1
}

H="$TMP/hev"
INC="-I$NATIVE_DIR/src -I$H/src -I$H/src/misc -I$H/src/core/include \
    -I$H/third-part/yaml/include -I$H/third-part/lwip/src/include \
    -I$H/third-part/lwip/src/ports/include \
    -I$H/third-part/hev-task-system/include"
CFLAGS="-O2 -g -Wall -Wextra -Werror -Wno-unused-parameter -std=c11"
mkdir -p "$TMP/obj"

$CC $CFLAGS $INC -c "$NATIVE_DIR/src/direct_config.c" -o "$TMP/obj/direct_config.o"
$CC $CFLAGS $INC -c "$NATIVE_DIR/src/direct_runtime.c" -o "$TMP/obj/direct_runtime.o"
$CC $CFLAGS $INC -c "$NATIVE_DIR/src/direct_relay.c" -o "$TMP/obj/direct_relay.o"
$CC $CFLAGS $INC -c "$NATIVE_DIR/src/direct_core.c" -o "$TMP/obj/direct_core.o"
$CC $CFLAGS $INC -c "$NATIVE_DIR/src/direct_hev.c" -o "$TMP/obj/direct_hev.o"

$CC $CFLAGS $INC -c "$NATIVE_DIR/tests/test_config.c" -o "$TMP/obj/test_config.o"
$CC $CFLAGS $INC -c "$NATIVE_DIR/tests/test_tunnel.c" -o "$TMP/obj/test_tunnel.o"

$CC -o "$TMP/test_config" "$TMP/obj/direct_config.o" \
    "$TMP/obj/direct_runtime.o" "$TMP/obj/test_config.o" -lpthread
$CC -o "$TMP/test_tunnel" "$TMP/obj/direct_config.o" \
    "$TMP/obj/direct_runtime.o" "$TMP/obj/direct_core.o" \
    "$TMP/obj/direct_hev.o" "$TMP/obj/direct_relay.o" -ldl "$TMP/obj/test_tunnel.o" \
    "$H/bin/libhev-socks5-tunnel.a" \
    "$H/third-part/yaml/bin/libyaml.a" \
    "$H/third-part/lwip/bin/liblwip.a" \
    "$H/third-part/hev-task-system/bin/libhev-task-system.a" \
    -lpthread

"$TMP/test_config"
"$TMP/test_tunnel"

if command -v javac >/dev/null 2>&1 && command -v java >/dev/null 2>&1; then
    mkdir -p "$TMP/java/com/v2ray/ang/directcore" \
        "$TMP/java/stubs/android/net" "$TMP/java/stubs/android/os" \
        "$TMP/java/stubs/android/content/pm" "$TMP/java/classes"
    cp "$NATIVE_DIR/android/com/v2ray/ang/directcore/"*.java \
        "$TMP/java/com/v2ray/ang/directcore/"
    cp "$NATIVE_DIR/tests/DirectCorePolicyTest.java" "$TMP/java/"
    cat >"$TMP/java/stubs/android/content/pm/PackageManager.java" <<'JAVA'
package android.content.pm;
public class PackageManager {
    public static class NameNotFoundException extends Exception {
        public NameNotFoundException(String name) { super(name); }
    }
}
JAVA
    cat >"$TMP/java/stubs/android/net/VpnService.java" <<'JAVA'
package android.net;
public class VpnService {
    public String getPackageName() { return "com.example.app"; }
    public static class Builder {
        public Builder addDisallowedApplication(String pkg)
                throws android.content.pm.PackageManager.NameNotFoundException { return this; }
        public Builder addAllowedApplication(String pkg)
                throws android.content.pm.PackageManager.NameNotFoundException { return this; }
        public android.os.ParcelFileDescriptor establish() { return null; }
    }
}
JAVA
    cat >"$TMP/java/stubs/android/os/ParcelFileDescriptor.java" <<'JAVA'
package android.os;
public class ParcelFileDescriptor implements java.io.Closeable {
    public int getFd() { return -1; }
    public void close() throws java.io.IOException {}
}
JAVA
    javac -d "$TMP/java/classes" \
        "$TMP/java/stubs/android/content/pm/PackageManager.java" \
        "$TMP/java/stubs/android/net/VpnService.java" \
        "$TMP/java/stubs/android/os/ParcelFileDescriptor.java" \
        "$TMP/java/com/v2ray/ang/directcore/"*.java \
        "$TMP/java/DirectCorePolicyTest.java"
    java -cp "$TMP/java/classes" DirectCorePolicyTest
else
    echo "SKIP java policy test: javac/java not found"
fi

echo "host tests passed"
