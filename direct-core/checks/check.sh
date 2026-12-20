#!/usr/bin/env bash
# No admin rights or real VPN required. Only AF_UNIX and localhost.
set -euo pipefail
cd "$(dirname "$0")/.."
base=$PWD
src=${HEV_SRC:-"$base/../hev-socks5-tunnel"}
test "$(git -C "$src" rev-parse HEAD)" = 74a76b9eca60f34b72f333f8664d353a0c9adf20
test -f "$src/third-part/lwip/src/core/udp.c"
tmp=$(mktemp -d "${TMPDIR:-/tmp}/direct-check.XXXXXX")
echo "Working directory $tmp"
(cd policy && go build -o "$tmp/direct-policy" ./cmd/direct-policy)
cc -shared -fPIC -pthread native/src/{direct_runtime,direct_config}.c -o "$tmp/policy.so"
python3 checks/contract.py "$tmp/direct-policy" "$tmp/policy.so"

cp -R "$src"/{src,third-part,Makefile,build.mk} "$tmp/"
cd "$tmp"
patch -p1 < "$base/native/patches/hev-direct.patch"
cp "$base"/native/src/{direct_hev,direct_core,direct_runtime,direct_config}.{c,h} src/
make -j4 static CFLAGS=-DDIRECT_LOOPBACK_TEST REV_ID=74a76b9 > host.log || { tail -40 host.log; exit 1; }
if [[ $(uname) == Darwin ]]; then
    # Avoid mixed GNU/BSD archive alignment on arm64.
    for dir in . third-part/{lwip,yaml,hev-task-system}; do
        find "$dir/build" -name '*.o' > "$dir/objects.txt"
        /usr/bin/libtool -static -o "$dir/host.a" -filelist "$dir/objects.txt" 2>> host.log
    done
    libs=(host.a third-part/{lwip,yaml,hev-task-system}/host.a)
else
    libs=(bin/libhev-socks5-tunnel.a third-part/{lwip,yaml,hev-task-system}/bin/*.a)
fi
cc -Isrc "$base/checks/runner.c" "${libs[@]}" -pthread -o runner
python3 -u "$base/checks/flows.py" ./direct-policy ./runner
if [[ $(uname) == Darwin ]]; then
    jdk=${JAVA_HOME:-$(/usr/libexec/java_home)}
    cc -dynamiclib -DANDROID -Isrc -I"$jdk/include" -I"$jdk/include/darwin" \
        "$base/native/src/direct_jni.c" "${libs[@]}" -pthread -o libdirectcore.dylib
    "$jdk/bin/javac" -d . "$base/native/android/com/v2ray/ang/directcore/"{DirectCore,DirectCorePolicy}.java "$base/checks/CheckBridge.java"
    "$jdk/bin/java" -Djava.library.path=. -cp . com.v2ray.ang.directcore.CheckBridge
fi
