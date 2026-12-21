# Direct Core Native (phase 1: Direct)

独立的 Android 原生 direct-core 模块。数据路径保持为：

```text
App -> VpnService (TUN fd) -> HEV/lwIP -> C 规则匹配 -> Direct socket / Reject
```

- 独立动态库：`libdirectcore.so`
- 独立 JNI 类：`com.v2ray.ang.directcore.DirectCore`
- HEV 基线固定为 `74a76b9eca60f34b72f333f8664d353a0c9adf20`；构建时只把 HEV
  复制到临时目录后应用 `patches/hev-direct.patch`，不改原始 submodule。
- 不创建本地 SOCKS 连接，不发 SOCKS 握手，不经 Xray；没有隐式 proxy 回退。
  `reject` 拒绝连接，未命中由 default 决定。拒绝时，不连接目标。
- TCP 与 UDP 均支持 IPv4/IPv6；TCP 复用 HEV/lwIP 原有拼接、缓冲、背压与半关闭
  逻辑，只把上游 socket 改为直连原始目标 IP/端口。
- UDP 按客户端源和每个目标 `(family, IP, port)` 单独建立直连 socket，回复注入
  lwIP 时使用目标源地址/端口，不同目标不会串包；处理发送失败/丢包、ICMP 错误、
  目标空闲超时、会话超时与关闭。
- C 端在启动前独立严格校验配置；规则只在 C 中按首条命中匹配，不在数据热路径
  跨 JNI/cgo。
- DNS 仅作为获准的普通 UDP/TCP 流量处理，不做域名识别。

## 目录

```text
direct-core/native/
  src/
    direct_config.c/.h     direct-v1 ASCII 严格解析与规则匹配
    direct_runtime.c/.h    不可变运行态配置、计数器、Android 自排除 fd 登记
    direct_hev.c/.h        HEV 会话钩子、直连 TCP、逐目标 UDP、HEV 配置生成
    direct_core.c/.h       生命周期/线程、启动握手、错误、统计
    direct_jni.c           JNI（类 com/v2ray/ang/directcore/DirectCore）
  patches/hev-direct.patch HEV 固定基线补丁（临时副本应用）
  android/com/v2ray/ang/directcore/
    DirectCore.java        JNI Java 声明与公开包装
    DirectCorePolicy.java  纯 Java 自排除/白名单策略（可宿主单测）
    DirectCoreVpn.java     VpnService.Builder 接入与守卫登记
  tests/
    test_config.c          C 配置/匹配/计数器/守卫单测
    test_tunnel.c          macOS/Linux 宿主回环 IPv4/IPv6 TCP/UDP 集成测试
    DirectCorePolicyTest.java
  scripts/
    run-host-tests.sh      复制 HEV 到临时目录 -> 打补丁 -> 宿主测试
    build-android.sh       NDK 构建 libdirectcore.so 并检查 JNI/架构
```

## 配置契约

Go 编译器生成的 UTF-8/ASCII 文件格式（每行 LF 结尾，无空行，单空格）：

```text
direct-v1 1500 reject
tcp 192.0.2.0/24 direct
```

- 第一行固定 `direct-v1 <mtu> <direct|reject>`，`mtu` 范围 `1280..9000`。
- 后续最多 256 条规则：`<tcp|udp|any> <canonical-cidr> <direct|reject>`。
- 严格拒绝：未知/缺失/多余字段、重复空格、前后空格、空行、CR/控制/非 ASCII、
  无末尾 LF、非规范 CIDR（主机位非零、前导零、IPv6 非 RFC5952 小写压缩形式等）、
  超范围前缀/MTU、超过 256 条、未知动作/网络。
- 规则按顺序首条命中，未命中走 `default`；没有隐式 proxy/回退。
- C API：`direct_config_parse` / `direct_config_load_file` /
  `direct_config_match`；启动前由 `direct_core_start` 再次校验，失败返回错误，
  不会创建线程或使用 tun fd。

## Android 接入方法

推荐直接使用打包好的 direct-core.aar。下面的代码在 VpnService 的工作线程执行，builder 应为新建且未添加任何包名的实例。

```java
// 1) 构建并建立 VPN 时必须应用自排除或测试应用白名单（不允许包含自身包）。
//    默认（allowedTestPackages 为空）把 selfPackage 加到 disallowed。
ParcelFileDescriptor tun = DirectCoreVpn.establishGuarded(
        builder, this /* VpnService */ /*, "com.example.testapp" */);

if (tun == null) throw new IllegalStateException("VPN unavailable");

// 2) 加载并启动；config 来自 Go Compiler 的 Compile() 输出或预编译配置文件。
boolean ok = DirectCore.start(configString, tun.getFd());
// 或 DirectCore.startFromFile(configPath, tun.getFd());
if (!ok) {
    String err = DirectCore.getLastError();
    DirectCoreVpn.closeGuarded(tun); // 失败时也由调用方释放
}
```

`DirectCore` 公开声明（`android/.../DirectCore.java`）：

```java
System.loadLibrary("directcore");
boolean start(String config, int tunFd);
boolean startFromFile(String path, int tunFd);
boolean stop();
boolean isRunning();
long[] getStats();                 // 16 项，见下表
void setDiagnosticsEnabled(boolean enabled); // 默认关闭，仅独立测试包显式开启
String getDiagnostics();           // 关闭时返回空串；开启时仅返回聚合 key=decimal 计数
String validateConfig(String config); // 合法返回 null，否则错误消息
String getLastError();
```

- **fd 所有权**：`tunFd` 始终归调用方（`ParcelFileDescriptor`）所有。direct-core
  只对 fd 设置非阻塞/使用它，启动、停止、失败都不关闭它；调用方必须在 `stop()`
  返回后才关闭 fd。`DirectCoreVpn.closeGuarded` 负责注销守卫并关闭。
- **自排除契约**：`DirectCore.start*` 拒绝未登记的 fd。`DirectCoreVpn` 从传入的
  `VpnService` 实例取自身包名，只有在把自身包加入 `addDisallowedApplication`，或
  仅 `addAllowedApplication` 指定的测试应用（且白名单不含自身包、无重复/空包名）
  之后才建立并登记 fd；否则 Java 策略抛错，原生侧对未登记 fd 返回 `false` 并给出
  错误，避免自身直连 socket 再次进入 VPN 形成套娃。宿主单测验证了策略与原生登记
  守卫。
- **退出/重启**：`stop()` 请求 HEV 停止并 join 工作线程，之后可再次 `start()`；
  重复 `stop()` 幂等。启动时若已有运行中实例则返回失败。
- **启动错误**：配置无效在启动线程前同步失败；HEV/lwIP/TUN 初始化失败通过
  启动握手等待线程退出并返回 `false`，错误由 `getLastError()` 读取。
- **计数** `getStats()` 返回 `long[16]`：
  `[0] tx_packets [1] tx_bytes [2] rx_packets [3] rx_bytes`
  （TUN/HEV 统计，来自 `hev_socks5_tunnel_stats`），
  `[4] tcp_direct [5] tcp_reject [6] tcp_connect_fail`
  `[7] tcp_bytes_up [8] tcp_bytes_down`
  `[9] udp_direct [10] udp_reject [11] udp_drop [12] udp_reply`
  `[13] udp_bytes_up [14] udp_bytes_down [15] udp_targets_active`。
- **诊断**：`setDiagnosticsEnabled`/`getDiagnostics` 与 JNI 默认关闭，不记录地址、域名、节点、凭证或内容；仅 `com.v2ray.ang.directtest` 测试开关会开启，日志标签 `DirectCoreDiag`。native 提供 `direct_core_set_diagnostics_enabled`/`direct_core_get_diagnostics` 供宿主和 JNI 使用。
- **超时**：运行时 HEV 生成配置使用 connect 10s、TCP 读写 300s、UDP 新会话 10s、
  UDP 读写 60s；UDP 无响应/目标空闲按 HEV 的 UDP 超时回收并释放 fd。

## 构建与验证

HEV 来源通过 `HEV_SRC` 指定（默认仓库根 `hev-socks5-tunnel`，需是对应固定
gitlink 的完整 checkout，含 third-part 子模块）；NDK 默认
`$HOME/Library/Android/sdk/ndk/27.0.12077973`，可用 `ANDROID_NDK_HOME` 覆盖。
脚本不会联网，不会改原始 HEV 或任何其他目录。

```sh
# 宿主配置单测 + 回环 TCP/UDP 集成测试 + Java 策略测试
HEV_SRC=/path/to/hev-socks5-tunnel direct-core/native/scripts/run-host-tests.sh

# Android NDK（默认全部 4 ABI；可 DIRECT_CORE_ABIS="arm64-v8a" 限定）
HEV_SRC=/path/to/hev-socks5-tunnel direct-core/native/scripts/build-android.sh
```

宿主脚本使用临时 HEV 副本并验证补丁、HEV 提交号（若 `.git` 可读）、C 配置
合同、回环原始 IP 包交换、拒绝路径、TCP 连接失败/客户端 RST 关闭、TCP 半关闭、
UDP 双目标隔离（同一客户端源端口发两个目标并检查回复源端口/内容）、UDP 拒绝、
UDP 超时回收、启动失败与 stop/restart。测试仅连接宿主回环地址，不访问外部目标。
宿主测试编译 HEV 时启用 `DIRECT_LOOPBACK_TEST`，临时把 HEV 虚拟 netif 地址设为
`198.18.0.1`/`fd00::1`，避免 lwIP pretend 路径与回环测试目的地址
`127.0.0.1`/`::1` 冲突；生产/Android 构建保持原版 HEV 行为，不限制 IPv4/IPv6 目标。

Android 脚本产出 `direct-core/native/build/android/libs/<abi>/libdirectcore.so`
（构建产物 `.so` 已在仓库 `.gitignore` 忽略），并校验每个 ABI 的
`JNI_OnLoad` 导出及类名 `com/v2ray/ang/directcore/DirectCore`。本次已验证全部
`armeabi-v7a arm64-v8a x86 x86_64` 成功构建（ELF ARM/ARM64/x86/x86-64）。

## 本次测试结果

- `run-host-tests.sh`（macOS 宿主，回环 raw IP 交换）：
  `config tests passed`、`tunnel tests passed`、`java policy tests passed`。
- `build-android.sh`（NDK 27.0.12077973，android-24）：
  4 个 ABI 的 `libdirectcore.so` 全部生成，`JNI_OnLoad` 与 JNI 类名检查通过。
- `hev-direct.patch` 使用固定 HEV `74a76b9eca60f34b72f333f8664d353a0c9adf20`
  临时副本应用，原始 HEV 与 `hev-socks5-tunnel` 子模块未修改。

## 未测边界

- **Not run（设备/模拟器）**：用户明确本轮禁止 adb/模拟器/手机，未在 Android
  VpnService 真实 TUN fd、真实应用进程或 Android 运行时验证 JNI 注册、VPN 生命周期
  与自排除/白名单行为；仅验证了 NDK 编译、JNI 符号/类名、宿主 C 守卫与 Java 策略。
- **Not run（性能/功耗）**：未做 300 MiB / 5 MiB/s 局域网 TCP 基准、CPU 秒/GiB、
  熄屏/亮屏 ABBA、TUN 字节完整性、空闲增量或唤醒测量；不能把编译通过或宿主回环
  测试当作设备通过。
- **Not run（Linux 宿主）**：本次只在 macOS 上运行宿主测试；脚本面向 POSIX
  macOS/Linux 编写，Linux 未在本机执行。
- 未包含后续里程碑：域名策略、FakeIP、真实代理出站/链式出口、Xray 接管、UI 或
  现有 App 模式改动；DNS 仅作为普通获准 IP 流量，不识别域名。
