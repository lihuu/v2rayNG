# 启动与前后台 CPU 定位/第一轮优化（2026-12-21）

## 测量与回归范围
R09（性能）、R05/R07（缺失或篡改规则文件必须失败）、R06/R10（入口与 UI 保持）。基准为已冻结 Go 版，不切 Rust、不移除原有协议和逻辑。不修改原应用或网关。本轮测量 APK `ceca659e980f3ab6af6c6defd1dcdd087cfdecf304fb65253132eda19f4ec465` 与基准仅差测试包启动阶段日志（无节点、域名、凭据或规则内容）。

### USB 真机（OnePlus 13T，同一节点与蜂窝网络）
首轮日志格式与缓冲区导致漏采，自动恢复网络后改用持续采集，未计入结果。随后 5 次冷（force-stop 测试包后启动 Activity，再点击）+5 次热（保留主进程），每次实际 egress 对照与 Google 1024B Range HTTP206 全通过。启动不含冷 Activity 启动本身，仅按钮点击到观察到 ready；ADB input 与日志轮询包含在观测总时间，不能当服务耗时。

| 时间 | 冷中位 | 热中位 |
|---|---:|---:|
| 点击→观察 ready | 811.3 ms | 336.5 ms |
| 服务启动→ready | 364 ms (351–398) | 247 ms (230–426) |
| 候选准备 | 84 ms | 38 ms |
| TUN establish | 10 ms | 6 ms |
| 激活 config（含 DNS） | 105 ms | 84 ms |
| 两个不同首跳 DNS 合计 | 66 ms | 61 ms |
| 配置完成→native start 返回 | 153 ms | 112 ms |
| 独立 Google 请求（非点击→网页） | 0.937 s | 1.160 s |

热启动 DNS 有一次 216ms +21ms，服务耗时 426ms；并无稳定的秒级规则编译或域名解析瓶颈。首个网络请求本身约 1 秒，不能与服务启动混淆。启动非持久缓存收益尚待对照。样本较小，不声称 p95。

### 同一测试 VPN，实际空闲 CPU（USB、蜂窝）
| 场景 | 时间 | 主进程 CPU(s) | VPN daemon CPU(s) |
|---|---:|---:|---:|
| 前台显示连接页 | 30.37s | 14.97 | 0.14 |
| Home 背景 | 30.37s | 0.44 | 0.24 |
| 熄屏 | 60.37s | 0.98 | 0.38 |

前台主进程约 49% 单核，显著高于背景约 1.45% 和熄屏约 1.62%；熄屏内核约 0.63% 单核。原短流量对照 daemon CPU 新旧 0.40 vs 0.41s，本次后台无旧包长窗同负载对照，因此不能推导电量优势或真实旧新差额。

## 修复
- 首次激活复用 prepareCandidate 冻结的规则集路径/摘要清单，移除 Kotlin 层重复文件校验，native New 仍重新 read/hash/UTF8 验证和编译；清单缺失直接失败。保持 reload 原有 provider 重新校验行为、规则顺序及节点冻结。新增 Kotlin `initialActivationReusesFrozenGeoSitePathsButReloadRevalidates`、Go `TestGeoSiteFileChangedAfterPreflightRejectsActivation`（修改或删除预检过的文件后，新激活必须失败）。
- 发现 `OrbitalConnectButton` 无条件建立无限动画；相位在 Composable 读取，导致每帧重组，不仅绘制。改为 idle/不可见不创建动画；可见且活动保持原 2/7s 动画周期，相位及 pulse 移到 Canvas draw（不改颜色、尺寸、轨道、按钮或功能）。
- `MainScreen` 连接计时原每秒无条件循环；连接计时仅可见时更新，后台取消，恢复按 monotonic session 起点重算。新增 `HomeAnimationWorkTest`，覆盖三个状态、可见性变化、取消与正确恢复时间；未因省资源关闭用户已启用功能。
- 新测试最初 API 未实现导致编译红灯；实现后 29 条规则用例+2 条 UI 工作用例通过，Go 两条 file-backed 定向测试通过（原模块缓存丢失，仅重新下载已有 go.mod/go.sum 锁定依赖，未更改版本）。中间版本标准回归 policy/engine/LAN/JVM 通过，外部 Xray fixture 未运行。最终 APK `97c93cd6fcffc76287e1ac27222583440f035dae32d93d6c259dc4d832743b34`，ARM64，Gradle --no-daemon。

## 待确认
第一次屏幕关闭后系统锁屏，UI 无法正常停止 VPN；用只针对测试包的 force-stop 关闭，确认 Wi-Fi=1、路由 wlan0、无 TUN，未绕过锁屏。优化版 17:10:57 安装，用户解锁后重试；第一次没采到任何分段日志，已还原，第二次持续采集与延长网络/界面稳定时间，完成第二次真实复测，结果见下。最终完整宿主回归 policy/engine race+vet/LAN/376 JVM/native/JNI-TUN 均 PASS；外部 Xray MUX/Vision fixture 及完整真机矩阵 NOT RUN。原始 JSON 及优化 APK 保存在本机 `~/git/v2rayNG-baselines/2026-12-21-startup-ui-profile/`（无节点/出口信息），旧 Go 基准不变。

## 最终真机对照（同一网络与配置）

| 启动中位数 | 冷启动前 → 后 | 热启动前 → 后 |
|---|---:|---:|
| 点击→ready (ms) | 811 → 824 | 336 → 342 |
| 服务→ready (ms) | 364 → 371 | 247 → 231 |
| Google 请求 (ms) | 937 → 1068 | 1160 → 1033 |
| 候选准备 (ms) | 84 → 87 | 38 → 37 |
| 激活配置（含 DNS）(ms) | 105 → 81 | 84 → 64 |
| 配置完成→native 返回 (ms) | 153 → 157 | 112 → 109 |
| 激活配置扣除 DNS (ms) | 39 → 17 | 22 → 8 |

| CPU 秒数（同场景时长，主进程/daemon） | 原版 | 新版 |
|---|---:|---:|
| foreground (30.4/30.4s) | 14.97/0.14 | 12.65/0.15 |
| background_home (30.4/30.4s) | 0.44/0.24 | 0.01/0.14 |
| screen_off (60.4/60.4s) | 0.98/0.38 | 0.00/0.28 |

优化前后各 10 次真实 egress 验证、Google HTTP 206 成功。CPU 测试是单次短窗，非电池或长时功耗对照；未运行完整协议、Wi-Fi LAN 或所有场景真机矩阵。

**结论：** 非 DNS 激活配置中位数冷 39→17ms、热 22→8ms，已证明确切重复工作的减少；端到端冷/热点击就绪差别小，不声称明显加速。前台全 App CPU 时间 15.11→12.80s（约 -15%）；Home 背景 0.68→0.15s（约 -78%）；熄屏 1.36→0.28s（约 -79%），主进程 0.98→0.00 秒（/proc 的 10ms tick 分辨率），显示这次短窗中的 UI 后台无效工作基本消失。不能据此宣称内核/电池耗电降低 79%，daemon 短窗有变动。后续如需要严谨发布结论，以同 UI 同规则的长时重复 A/B、拔线电量和高吞吐实测为准。

17:17 已验证 USB 测试结束，Wi-Fi=1、wlan0 路由、VPN=false、自动息屏 1,800,000ms（30 分钟，保留密码和安全锁），独立 APK 安装时间 17:10:57，常驻 Gradle/Kotlin daemon 未发现。原应用、网关未动。`git diff --check` PASS；未 commit/push，保留既有工作树与固定基准。
