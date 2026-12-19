# Fork Baseline Record

- **Fork Date**: 2026-12-19
- **Integration Branch**: `codex/android-personal-fork`
- **Integration Worktree**: `/Users/lihu/git/v2rayNG/.worktrees/codex-android-personal-fork`
- **Upstream Remote**: `https://github.com/2dust/v2rayNG.git` (`master`)
- **Locked Upstream Fork SHA**: `c149b06cdcc7b548e83e2146be3cf268db8442b0` (`2026-12-18 up 2.4.7`)
- **Fork Strategy**: One-time upstream sync complete. Independent evolution going forward — no routine merges, rebases, or automatic upstream sync. Security fixes are cherry-picked selectively with source SHA, regression tests, and revert notes.

## Source Commits Integrated

| Source | SHA | Purpose |
| --- | --- | --- |
| `upstream/master` | `c149b06c` | Clean v2.4.7 Jetpack Compose baseline |
| `master` | `960025cf` | Approved `Emerald Minimal Utility` `DESIGN.md` & design tokens (re-implemented natively in Compose) |
| `codex/android-policy-247` | `ae46ec96` | Domain routing, independent Xray chains, rule subscriptions, 5 unit test suites, independent `com.v2ray.ang.fdroid.policytest` test package |
| `codex/android-shared-rules` | `a032df82` | `bench/power/` power benchmark scripts |
| `codex/android-function-roadmap` | `38ff0773` / `e389afe9` | `docs/android-function-roadmap.md` & `docs/android-agent-handoff.md` |

## Abandoned / Not Merged

- `codex/android-policy-247@cc783d9e`: Alternative Material 3 UI experiment (explicitly abandoned per handoff; NOT merged).

## Build Environment & Dependencies

- **JDK**: Eclipse Adoptium OpenJDK 21.0.13 (Temurin)
- **Android SDK**: `compileSdk` / `targetSdk` per v2.4.7 (`local.properties` points to `/Users/lihu/Library/Android/sdk`)
- **NDK override**: `27.0.12077973`
- **ABI**: `arm64-v8a`
- **Native libs**: Copied from verified `codex-android-policy-247` build (`libv2ray.aar` 61,990,203 bytes matching `v26.12.11`, `libhev-socks5-tunnel.so`, `libhevsockstun.so`).
- **Build & Test Command**:
  ```bash
  cd V2rayNG
  JAVA_HOME=$(/usr/libexec/java_home -v 21) bash gradlew \
    -PABI_FILTERS=arm64-v8a \
    -PNDK_VERSION=27.0.12077973 \
    :app:assembleFdroidDebug :app:testFdroidDebugUnitTest --no-daemon
  ```

## Clean Upstream Baseline Results (`c149b06c`)

- `:app:assembleFdroidDebug`: `BUILD SUCCESSFUL in 37s`
- `:app:testFdroidDebugUnitTest`: `tests=233, failures=0, errors=0, skipped=0`
