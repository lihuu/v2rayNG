# Go 内核启动与后台 CPU 定位（2026-12-21）

范围：R09，当前 `codex/direct-core` 的已固定基准（HEAD `5d189e18` + 2026-12-21 源码增量），不改产品行为、不引入 Rust。基准原始 APK SHA 见 `2026-12-21-kernel-baseline-and-rust-direction.md`。

## 1. 已确认的耗时路径

独立规则模式启动 `CoreVpnService.handleIndependentTestStart` → `prepareRuleSession` → `prepareCandidate` → `planGeoSite`、冻结绑定、构造预检 JSON；随后建立 TUN → `launchIndependentDirectCore` → `buildIndependent` → `buildActivationConfig` → **再次** `planGeoSite`、构造激活 JSON、串行解析独立首跳域名 → Native start → `route.New` → 成功版本记录/通知。`PreparedCandidate.configJson` 在准备阶段构建后未随会话传入激活阶段（但两类配置的 endpoint 字段不同，不能直接复用未解析 JSON）。

固定的每个 GeoSite 文件在 Kotlin 路径读取两次、每次 `Files.readAllBytes`、SHA256 及 UTF-8 解码；Go `loadRuleSetFiles` 另有一次独立读取、SHA256、UTF-8 验证。前两次存在明确重复；最后一次必须保留，以免文件损坏/替换导致错误启动。不要用修改时间代替内容验证，不要放宽原验证、节点冻结、取消与 fail-closed 条件。

`DirectCoreProfileMapper.buildRuleTextConfig` 按绑定/跳序解析首跳域名，每个不同域名的预算 4000ms，单个 DNS server 尝试 1200ms；同一激活内已用 `resolvedHosts` 去重；内层落地域名通过前一跳解析，不走物理 DNS。故 DNS 延迟可能占据秒级，但当前未实测每次耗时，不能定性为已确认根因。优先记录 resolve 数、各次延迟（不记录域名/IP）、是否超时/取消，以及 TUN establish、Go start、通知时间。

## 2. 可复现的主机测量（不是手机耗时）

同一公开 GeoSite CN 物化文件：108260 行，2,876,870 bytes，SHA256 `25b67f21ea263a3e8cd6b809ce328c1729b5d02e07af90ecc65f9de912b87ff0`。运行已固定的主机 profile/optimized 对照二进制，均以单独、已初始化运行时的 `route.New` 测量。

- 优化后激活：70.17 / 68.10 / 69.78 / 68.60 / 68.87 ms，中位数 68.87ms；预检 74.43 / 69.62 / 68.00 / 66.69 / 67.91ms。
- 优化前激活：81.08 / 80.57 / 84.02ms；预检 92.36 / 84.70 / 85.91ms。规则内存优化已有收益，但单次编译主机延迟由约 81 降至 69ms，绝非秒级。
- Java 25 实际 `GeoSiteCatalog.verifyMaterializedRuleSet` 对同文件首次调用 33.46ms（含类/算法初始化），其后 4.50 / 2.15 / 2.13 / 1.91 / 1.93 / 1.95 / 2.06ms。手机 ART/存储不同，多个规则集总量也不同。不能据此跳过文件校验或断言它是最大瓶颈。

## 3. 后台 CPU 的证据与候选

固定的蜂窝 ABBA 12MiB/1MiB/s 传输：新旧 VPN daemon 0.40 vs 0.41s（没有显著差异）；主进程新 0.375 vs 0.260s（差 0.115s）；整 App 0.775 vs 0.670s。空闲 20s 主进程新 0.625 vs 0.435s、daemon 新 0.22 vs 0.61s；旧 daemon 空闲基准此前 0.30s，有漂移。不能从 12 秒样本得出电量结论。

新 UI `MainScreen.kt` 有一个新增的 `LaunchedEffect(isRunning)`，每秒读取时钟并更新连接时长状态；对照分支 `codex/android-policy-247`（cc783d9e）的相应文件没有此计时循环。该 effect 没有按可见生命周期停止，且计时状态在父 Composable 中；主界面移到后台时是否仍维持组合需要真机验证。它是主进程 CPU 候选，不是已证明的热点。优先检验前后台/熄屏计数与线程 CPU，并确保计时只在可见时更新，恢复前台按单调时钟重算，保持显示正确。

`NotificationManager.startSpeedNotification` 条件开启后每 3 秒轮询；独立内核 `queryAllOutboundTrafficStats` 直接返回空表，零速仍有周期唤醒；只有偏好开启才有此路径。测试专用诊断轮询每 5 秒且受独立诊断开关控制。两者须先实测是否开启与占比，不能把删除功能当成优化。

## 4. 下一轮验证与优化顺序

1. 先做真机分段测量（冷/热启动、至少各 10 次，同配置同网络、点击→候选准备→TUN→端点 DNS→native ready→首个真实请求分别记录，p50/p95），并验证实际 native compile=1。去掉 Kotlin 重复读取前先加损坏/缺失/启动过程中替换/节点变更回归，必须保留 native 最终内容验证。
2. 主进程和 VPN daemon 分开：屏幕关闭 2–5 分钟、前台连接计时、固定吞吐、空闲，采集 PID/thread CPU、调度唤醒及实际流量；同样 UI 与功能设置。先从每秒 UI timer 与无效测速轮询验证，证据充分后再动。长时耗电另做拔线、同网络、同负载对照；USB 充电 CPU 数据不是耗电测量。
3. 若 DNS 占主要延迟，在不跨网络缓存、不放宽校验、不中断取消/失败的条件下，再研究独立首跳并行解析/按网络和 TTL 管理缓存。若规则编译仍超过 100ms 且占冷启动总时间 >20%，再评估持久化编译缓存；不盲目加缓存或强行 GC。

真机本轮只读核对：USB 可见；当前路由 wlan0、VPN 未启用；现存 logcat 没有可用的历史启动 INFO 分段事件。未改变 Wi-Fi/VPN、未安装 APK、未改源码、未运行新手机性能实验。以上是主机实测与静态调用链候选，不是手机启动/后台 CPU 根因已被实锤。没有新产品功能需要验收；git diff --check 通过。
