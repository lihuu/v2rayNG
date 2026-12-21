# LAN 直连规则块与 arm64 快速开发验收（2026-12-21）

状态说明：在现有工作树 `codex/direct-core` 完成两项小任务，保留全部既有未提交改动；未新建 worktree，未安装手机，未提交或推送，未修改旧 Xray / 旧 dat / 成熟协议库 / 原 App 路径，也未扩大为 GeoIP。本轮只运行了定向 Go 测试、定向 Kotlin 测试和一次 arm64 独立 APK 快速构建；未重复四 ABI 全量构建或两版全量测试。

## 1. arm64-v8a 单 ABI 快速开发

### 实现

- `direct-core/package-android.sh`、`direct-core/engine/android.sh`、`direct-core/native/scripts/build-android.sh` 均读取并校验 `DIRECT_CORE_ABIS`（默认仍为 `armeabi-v7a arm64-v8a x86 x86_64`）：拒绝空值、未知 ABI、重复 ABI。校验贯穿 NDK native、Go 共享库、JNI/Go 符号检查与产物 ABI 目录核对；发布默认仍为四 ABI。
- 新增 `direct-core/dev-arm64.sh`：
  - 固定 arm64-v8a 单 ABI，使用独立输出 `direct-core/native/build/dev/arm64-v8a/direct-engine.aar`，不覆盖 `V2rayNG/app/libs/direct-engine.aar` 完整四 ABI AAR。
  - 按 native/Go/Java direct-core 输入及 HEV revision 计算指纹，只有这些输入变化或 AAR 缺失才重建 AAR；App Kotlin 代码变化不重建 AAR。
  - 默认使用本机缓存 JDK 21、Android SDK、NDK `27.0.12077973`、只读 HEV 工作树 `~/git/v2rayNG/.worktrees/codex-android-policy-247/hev-socks5-tunnel`，并强制 `GOPROXY=off`、`GOSUMDB=off`、Gradle `--offline --no-daemon`。
  - 可附加 Gradle 任务参数；默认执行 `:app:assemblePlaystoreDebug`。
- `V2rayNG/app/build.gradle.kts` 新增仅限 `DIRECT_CORE_TEST_BUILD=true` 的 `-PDIRECT_CORE_AAR=<绝对路径>` override：
  - 先校验 AAR 的 `jni/<abi>/libdirectcore.so` 与 `libdcengine.so` 集合与 `ABI_FILTERS` 选择集合完全一致；非测试包或不匹配 ABI 直接失败。
  - 启用 override 时从原 `fileTree` 排除 `direct-engine.aar`，再以 `files(...)` 引入单个开发 AAR，避免重复消费两个 direct-engine。
  - 普通/发布构建未指定 override 时行为保持不变。

### 实际验证与耗时

- 快速命令与成功结果：
  ```sh
  bash direct-core/dev-arm64.sh \
    :app:testPlaystoreDebugUnitTest --tests 'com.v2ray.ang.core.DirectCoreRulesTest' \
    :app:assemblePlaystoreDebug
  ```
  - 首次 arm64 AAR 构建（含 native、Go、Java，单 ABI）：`6s`。
  - 同一次成功调用 Gradle 定向测试 + 独立 APK：`22s`；脚本总耗时 `23s`（外部计时同样为 23s）。
  - 说明：首次成功前修正了两处构建脚本编译/DSL 写法（`ZipFile` import 与 `fileTree.exclude`），各耗时约 13s、9s，均为可逆修正；其后的成功调用已复用已生成的 arm64 AAR。
- 定向 Kotlin 测试：`:app:testPlaystoreDebugUnitTest --tests com.v2ray.ang.core.DirectCoreRulesTest` 通过，`tests="24" skipped="0" failures="0" errors="0"`（仅该类，未跑全量 JVM 套件）。
- App 代码变化复用验证：`touch V2rayNG/app/src/main/java/com/v2ray/ang/ui/mobile/DirectCoreRuleEditor.kt` 后执行 `bash direct-core/dev-arm64.sh :app:compilePlaystoreDebugKotlin`，脚本输出 `reusing AAR (app code/native unchanged)`，总耗时 `5s`（Gradle `4s`，任务 up-to-date）。
- 独立 arm64 APK：
  - 路径：`V2rayNG/app/build/outputs/apk/playstore/debug/v2rayNG_2.4.7-directtest_arm64-v8a.apk`
  - 大小 `61879632` bytes；SHA-256 `36656f10b5a53106b9bc174dcd837de944ee76afe29cf1c324750d01d6cb1e33`
  - 包内仅含 `lib/arm64-v8a/libdirectcore.so` 与 `lib/arm64-v8a/libdcengine.so`（无其他 ABI 的 direct-core 库）。
  - 开发 AAR：`direct-core/native/build/dev/arm64-v8a/direct-engine.aar`，SHA-256 `584c7427a71834b3ed28753721f876c68bdae9cb8fc13a88047b1866d018fcbb`；仅含 `jni/arm64-v8a/` 两库和 `classes.jar`。
  - APK 内 `libdirectcore.so` SHA-256 `b61855a83490770faf1bc7bc800dfbf989cec0c325ae0293b4c17c020a8c6aa0` 与开发 AAR 的 arm64 文件一致，证明消费的是开发 AAR 而非 `app/libs` 完整 AAR（完整 AAR 的 arm64 `libdirectcore.so` 为 `4f4ec37e96fba7c52969335b85cba92c99d4620e4f34a57fc9a43d10c6f2b330`）。
  - APK 内 `libdcengine.so` SHA-256 `c6d9bec3d2c32edd90eb7b19bb0315bb1f304b2a165bc0106b8771133e787e1a`，与用 NDK 27 `llvm-strip --strip-unneeded` 处理开发 AAR 中 `libdcengine.so`（原始 `c93a4b89...`）的结果逐字节一致，属于 Gradle/NDK 打包 strip 差异。
- 完整四 ABI AAR 未被覆盖：`V2rayNG/app/libs/direct-engine.aar` SHA-256 仍为 `c3ff499863d6f2a06c87d8f93b1c5b364c7b4d9913cd0100f85b097b3a455a2b`。
- 脚本/override 失败路径校验：
  - `DIRECT_CORE_ABIS="arm64-v8a arm64-v8a"`（package）返回 1：`duplicate DIRECT_CORE_ABIS entry: arm64-v8a`。
  - `DIRECT_CORE_ABIS="arm64-v8a bogus"`（engine）返回 1：`unsupported DIRECT_CORE_ABIS entry: bogus`。
  - Gradle `-PABI_FILTERS=x86_64` + arm64 开发 AAR 返回 1：`DIRECT_CORE_AAR ABIs ... must match selected ABIs [x86_64]`。
  - `DIRECT_CORE_TEST_BUILD=false` + `DIRECT_CORE_AAR` 返回 1：`DIRECT_CORE_AAR requires DIRECT_CORE_TEST_BUILD=true`。
- `git diff --check` 通过。

## 2. LAN 直连规则块

### 实现

- `DirectCoreRules.kt` 新增 `DirectCoreLanRules`：
  - 规则块固定包含 `10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`169.254.0.0/16`、`fc00::/7`、`fe80::/10`，全部为 `IP-CIDR`/`IP-CIDR6` + `DIRECT,no-resolve`；不默认加入 CGNAT（100.64/10）、广播、组播或公网。
  - 新草稿默认规则文本直接可见该块（`defaultRuleText()`）；已有快照的 `ruleText` 不迁移、不静默修改，仅在用户点击按钮时显式编辑。
  - `insert()` 一键插入/整理：保持用户已有显式规则在其之前，块固定在 `FINAL` 之前；若用户把块放在显式精确/REJECT 例外之前，重新插入会把规范块移到显式规则之后，保证显式例外首条命中；对已有同 CIDR 的无条件规则不重复添加；清理重复 `FINAL` 并保证 `FINAL` 唯一且在末尾；重复插入结果幂等。
- `DirectCoreRuleEditor.kt`（仅独立 directtest 包）新增“插入局域网直连”按钮、新草稿默认文本及说明：仅匹配字面 IP/CIDR，不解析 `.lan`/`.local`/mDNS 或改变系统 DNS；例外精确 IP/REJECT 放块之前。
- Go 路由/FakeIP 现有实现已满足首条命中、未命中默认代理、FakeIP 先恢复域名或 fail-closed，未重写已正确 Go 生产代码，仅新增回归测试 `direct-core/engine/route/lan_test.go`。

### 定向测试结果与实际耗时

命令（`direct-core/engine` 下）：
```sh
GOPROXY=off GOSUMDB=off go test -tags with_utls -count=1 -run '^TestLan' ./route -v
```
结果：`PASS`，3 项测试全部通过，测试进程实际耗时约 `1s`（Go 内部 `0.326s`）：
- `TestLanDirectBlockMatchesOnlyRequiredLANRanges`：覆盖六个 LAN 段边界、非 LAN 边界、CGNAT、广播、组播、公网、IPv6 ULA/链路本地边界、`fec0::/10` 外、组播 `ff02::1` 与 loopback 不误直连。
- `TestLanDirectBlockPriorityAndNativePlanOrdering`：覆盖显式精确 REJECT/代理规则优先、LAN 命中、`NativePlan` 总行数上限、FakeIP v4/v6 reject 位于所有 LAN 规则之前、显式规则先于 LAN 直连块。
- `TestLanDirectBlockFakeIPv4IPv6ReverseOrFailClosed`：覆盖已分配 FakeIP v4/v6 先反查域名并按域名规则代理而非被 `fc00::/7` 误直连；未知 FakeIP v6（位于 FakeIP 池且重叠 ULA）fail-closed 拒绝且不拨号；真实 ULA/链路本地字面 IP 仍命中 LAN 直连。
- Kotlin 定向测试新增覆盖：新草稿默认可见 LAN 块、仅含要求 CIDR、不含 CGNAT/广播/公网通配、已有快照加载不静默改写且不写存储、插入幂等、显式精确/REJECT 优先、同 CIDR 不重复、`FINAL` 唯一末尾、构建配置 `ruleText` 合法。

### LAN 域名 / mDNS / 系统 DNS 与字面 IP 的边界

- 独立全双栈 TUN 捕获全部流量后，LAN 直连块只匹配**字面 IP/CIDR**目标（`no-resolve` 不会触发额外 DNS），且仍遵循用户显式规则首条命中、未命中走默认代理。
- LAN 域名（如 `.lan`、`.local`、家庭网关主机名）不会因为解析结果落在 RFC1918/ULA 网段就自动视为 LAN 块命中：目标若以域名进入规则/代理，走域名规则与默认代理；若经 FakeIP，先由 Go 恢复原域名身份，未知/过期 FakeIP fail-closed，不会因 ULA 重叠误直连。
- mDNS / LLMNR 多播与广播（如 `224.0.0.251`、`ff02::fb`、广播地址）未加入默认块，也不在本次范围内；系统 DNS / Private DNS / DoT/DoH 解析路径与 VPN 内 DNS（Go 截获 53 端口返回 FakeIP/拒绝）不同，本块不修改系统 DNS、不绕过 VPN、不调整家庭网关或局域网设备。
- 因此本块解决的是“已知字面 LAN IP 直连”，不是“自动发现/解析局域网主机名”；真机上的局域网设备访问、mDNS、系统 DNS 行为未验证，不能声称已完成真机验收。

## 3. 未验证范围与保留事项

- 未运行四 ABI 完整 AAR 重建、发布包构建或 `checks/check.sh` / native 宿主测试：本轮未改 native C 行为与 Go 生产路由代码；发布默认四 ABI 仅由脚本/Gradle 配置保留，未在本轮重新构建四 ABI 验证。
- 未运行普通版与独立测试版两套全量 JVM 测试、F-Droid 变体、Go 全量 `-race`/`vet`；本轮仅运行上述定向测试。未运行 `:app:lintPlaystoreDebug` / `:app:lintFdroidDebug`。
- 未在手机或模拟器安装/启动独立 APK，未验证 Compose 按钮实际点击、真实 VPN 启动、真实 LAN 设备访问、FakeIP 双栈连接、mDNS/系统 DNS、网络切换或家庭网关行为。上述均属于 `Not run`，需要设备验收；APK 产出不代表运行时已验证。
- 未实现 GeoIP，未修改旧 Xray/旧 dat/协议库/原 App，未提交、未推送，未新建 worktree。

## 4. 真机交付补记（00:16）
- 用户明确要求立即装机。APK SHA-256 36656f10b5a53106b9bc174dcd837de944ee76afe29cf1c324750d01d6cb1e33，包 com.v2ray.ang.directtest，USB ADB 5041 对一加 PKX110 覆盖安装成功，lastUpdateTime=2026-12-21 00:16:09，启动 MainActivity 成功。
- 已确认开发 AAR 单 arm64，完整 AAR 四 ABI SHA256 c3ff499863d6f2a06c87d8f93b1c5b364c7b4d9913cd0100f85b097b3a455a2b 未覆盖。APK 的两库与开发 AAR 对应（Go 库经 NDK 27 llvm-strip 后逐字节相同）。
- 交付供用户自行立即验证；本次未修改运行中规则、Wi-Fi、原 App 数据或家庭网关。安装和打开成功不等于 LAN/GeoSite 实际功能验收。
- 用户要求强制将快速装机交付作为项目流程，已添加到当前分支 AGENTS.md。
