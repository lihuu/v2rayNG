#!/usr/bin/env bash
# Repeatable host regression gate. Never modifies VPN, device, gateway, or user config.
set -uo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$root"
mode="${1:-}"
if [[ -n "$mode" && "$mode" != "--full" ]]; then echo "usage: $0 [--full]" >&2; exit 2; fi
out=$(mktemp -d "${TMPDIR:-/tmp}/direct-regression.XXXXXX")
export GOPROXY=off GOSUMDB=off
export HEV_SRC="${HEV_SRC:-$HOME/git/v2rayNG/.worktrees/codex-android-policy-247/hev-socks5-tunnel}"
if [[ ! -d "$HEV_SRC/src" ]]; then export HEV_SRC="$root/hev-socks5-tunnel"; fi
if [[ -z "${JAVA_HOME:-}" && -x "$HOME/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java" ]]; then
    export JAVA_HOME="$HOME/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home"
fi
failed=0
run() {
    local name=$1; shift
    echo "[RUN] $name"
    if "$@" >"$out/$name.log" 2>&1; then
        echo "[PASS] $name"
    else
        echo "[FAIL] $name"
        tail -40 "$out/$name.log"
        failed=1
    fi
}
echo "Revision: $(git rev-parse --short HEAD); worktree: $(git status --porcelain | wc -l | tr -d ' ') dirty paths"
echo "Logs: $out"
run policy bash -c 'cd direct-core/policy && go test -race -count=1 ./... && go vet ./...'
run engine bash -c 'cd direct-core/engine && go test -json -race -count=1 -tags with_utls ./... && go vet -tags with_utls ./...'
python3 - "$out/engine.log" <<'PY'
import json, sys
for line in open(sys.argv[1]):
    try: row=json.loads(line)
    except ValueError: continue
    if row.get("Action") == "skip" and row.get("Test"):
        print("[NOT RUN] engine:", row["Package"], row["Test"])
PY
run lan-fixture python3 direct-core/checks/device-probe/test_fixture.py
run android-jvm bash direct-core/dev-arm64.sh :app:testPlaystoreDebugUnitTest :app:compilePlaystoreDebugKotlin
if [[ "$mode" == "--full" ]]; then
    run native bash direct-core/native/scripts/run-host-tests.sh
    run jni-tun env WITH_ENGINE=1 bash direct-core/checks/check.sh
else
    echo "[NOT RUN] native/JNI/TUN full integration (--full)"
fi
if [[ -z "${XRAY_MUX_TEST_BINARY:-}" ]]; then
    echo "[NOT RUN] official Xray MUX interop fixture (XRAY_MUX_TEST_BINARY)"
fi
echo "[NOT RUN] Android real-device matrix: requires authorized test window; see docs/direct-core-regression-gate.md"
echo "[NOT RUN] full performance and backup/restore acceptance"
echo "Host result: $([[ $failed == 0 ]] && echo PASS || echo FAIL); NOT RUN is never acceptance."
exit "$failed"
