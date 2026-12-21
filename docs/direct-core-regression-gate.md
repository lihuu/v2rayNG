# Direct-core 开发和回归验收规范

基准：[正式交接需求](2026-12-20-v2raynew-requirements-handoff.md)、[阶段功能范围](2026-12-21-direct-core-product-scope.md)。2026-12-21 上午回归故障：用户报告 Wi-Fi 下互联网及 WiFi Mic 局域网失败；测试包与 01:03 构建 SHA256 一致，v13 激活，尚无故障时的内核计数。**未通过，禁止作为已完成阶段验收。**

## 工作流（所有 coding agent）
需求/验收编号 → 失败复现或新增测试 → 最小修复 → 定向用例 → 自动化回归 → ARM64 构建 → 真机回归（最终配置、恢复后再次验证）→ 报告 → 提交。验收按实际证据，PASS / FAIL / NOT RUN，缺失不能用构建成功替代。开发中可快速安装供调试；仅通过全部适用用例才能称阶段完成。所有未解决故障保持可追踪。禁止自动修改原版 APP、生产网关、Wi-Fi 或 VPN；仅在维护窗口经授权运行设备用例。

## 回归矩阵
| ID | 场景/必须断言 | 验证方式 |
|---|---|---|
| R01 | 规则首条命中、精确/后缀/CIDR、端口和协议、FINAL、拒绝无外连 | Go route tests；真实入口核对 |
| R02 | 国内直连、国外代理、两个具名出口、共享 CDN 的 A/AAAA 不误投 | Go route/serve/real_dns tests；设备使用可观测服务端确认实际出口 |
| R03 | Wi-Fi 下 LAN 单播 TCP/UDP、IPv4/IPv6、mDNS/广播发现、WiFi Mic 真实传输；本机网络主机须直连 | Kotlin VPN 路由计划 + Go LAN/选项组合 + 真机探针/真实应用；不得将 ADB 连通等同于应用 UDP 成功 |
| R04 | 默认/全局/自定义规则，FakeIP 开/关、嗅探/分片/MUX 组合，VPN DNS/虚拟地址不被 LAN bypass 吃掉 | Go options/lan tests、Kotlin snapshot/policy tests；Android 真机组合 |
| R05 | DNS A/AAAA、共享 IP、过期缓存、重启后 stale FakeIP、错误/拒绝不直连泄漏 | Go fake/real DNS; JNI/TUN; 真机冷/热启动 DNS |
| R06 | 两种网络（Wi-Fi/蜂窝）切换、熄屏、VPN 撤销、重复启动停止、服务重启、最终设置恢复后仍联网 | bridge/native/JVM lifecycle；真机 USB ADB，独立网络源和时间戳 |
| R07 | GeoSite/GeoIP 缓存、更新失败及回滚、缺失损坏、重装/跨设备备份恢复、绑定失效 | Java CheckGeoSite/Subscriptions、Go geosite、Kotlin rule tests；跨设备恢复与 GeoIP 独立更新未验 |
| R08 | VLESS/REALITY/Vision/XUDP、普通 TCP MUX、错误凭据与断网、分片 | Go outbound tests + native TUN 真实回环；官方 Xray 测试端仅临时 fixture；实际节点需验 |
| R09 | 启动阶段耗时、CPU/内存/吞吐与耗电；旧版对照同设备同负载 ABBA | 待执行真实性能基准；配置变更时编译、按完整配置和数据版本缓存，启动复用，失效必重编译且不降级校验 |
| R10 | 旧核心隔离、旧 APP 数据不变、原 UI/备份/Wi-Fi 自动暂停不回退 | Kotlin JVM + 真机；旧核心物理剥离后也须回归 |

## 执行
- `bash direct-core/checks/regression.sh`: policy、Go engine race/vet、Kotlin 全套独立构建 JVM 用例。缓存 ARM64 AAR，Gradle offline/no-daemon。
- `bash direct-core/checks/regression.sh --full`: 上述加 native C、host JNI、合成 TUN 与回环协议端到端。若指定经过校验的 `XRAY_MUX_TEST_BINARY`，额外跑官方服务端互通；不指定即明确 NOT RUN。
- 结果日志默认只在临时目录，包含各命令退出码和跳过项；不得把凭据、真实节点地址或完整配置放到版本库。
- 手机验证用 USB ADB 优先，严格确认测试包、APK 哈希、最终快照与网络。Wi-Fi 本身能访问外网，不能据此证明代理；蜂窝验证需关闭 Wi-Fi，且必须有独立代理端证据。LAN 验证须使用真实独立客户端与局域网服务（TCP + UDP），不可只看规则预览。
- 预先记录手机 Wi-Fi、VPN、测试配置，结束还原；**还原后重新测试最终配置**，不能仅测试调试配置。测试失败保留状态/计数，不继续改动隐藏故障。无线 ADB 可能随 VPN/网络切换断开，断联即标 NOT RUN，不用猜测。
- 本文是验收方案，不是覆盖率或通过证明。设备测试场景必须逐项出具证据；未运行的场景不得标 PASS。

### R03 独立 UID 的 LAN TCP/UDP 探针
`bash direct-core/checks/device-probe/build.sh` 构建独立测试包 `com.v2ray.ang.directprobe`（非 VPN App UID，无 Gradle，临时签名）。仅在设备测试授权窗口安装该 APK，不覆盖正式版/测试版。Mac 运行 `python3 direct-core/checks/device-probe/fixture.py --bind <Mac_LAN_IP> --peer <phone_LAN_IP>`，按输出的 ADB 命令启动探针；Mac 必须收到手机源 IP 发来的随机挑战且手机必须确认收到原样 TCP/UDP 响应。先验证 VPN 关闭基线，再测试开启的最终快照；Wi-Fi 原始状态与最终配置恢复后复测。探针不绑定底层网络、不绕开 VPN，也不修改任何网络设置。此探针不覆盖组播发现和 WiFi Mic 实际应用协议，二者仍须单独验证。独立 app UID 是必须条件，不能用 VPN 自身进程的联网结果代替。

## 2026-12-21 首次基线（98587cc4 + 本次测试变更）
- 宿主机 full gate：policy 和 engine race/vet PASS，Go 277 条通过事件（含子用例）；2 个初始 skip 中 TestTunnelToVision 在 JNI/TUN 阶段实际通过，官方 Xray MUX fixture 未运行。
- Android JVM：354 用例，0 failure / error / skip；Kotlin 编译成功，Gradle offline/no-daemon。
- Native C、JNI/Preflight、合成 TUN 双轮 Vision、XUDP、双栈 DNS/FakeIP、拒绝与 Direct：PASS。
- 独立 LAN TCP/UDP 探针 APK 已构建并验证签名；Mac 回环 fixture 两项自测 PASS（TCP+UDP 原样回包；缺失 UDP 必须失败）。
- 真机 LAN/互联网现有故障未解决；独立 probe 尚未实际安装/运行，真实 Wi-Fi、蜂窝、应用组播发现、跨设备恢复、性能等仍 NOT RUN 或 FAIL。保留用户最终验收，不宣称项目已通过。

## 2026-12-21 12:22–12:32 USB 真机回归记录
- 基准：`98587cc4`，测试包 `com.v2ray.ang.directtest`，安装 APK SHA256 `0f52648b39071104f73d6613b500f4bfcd4d121f1e294a9aa961112fa9716756` 与本地完全相同。未改生产代码、节点、规则或核心开关。聚合诊断原已启用。USB ADB 用独立端口确认真机，原始亮屏 30 分钟，Wi-Fi 开、测试 VPN 关。
- **R03 LAN IPv4 TCP PASS（两轮）**：Chrome 使用唯一请求路径访问 Mac 临时 HTTP 服务，VPN 关闭及开启均得到服务器 200，服务端验证手机源 IP，手机渲染对应 LAN PASS。Wi-Fi→蜂窝→Wi-Fi 后再次启动 VPN，修正为并发 HTTP 夹具后关闭/开启均有新请求 200，重启后页面明确显示唯一 LAN PASS。第一次重启的单线程夹具请求等待 10 秒未返回，后续发现夹具自身端口占用/可能预连接阻塞；该轮不计通过或内核故障证据。
- **R03 WiFi Mic 待机连接 PASS（UI 层）**：初始 VPN 关闭时已连接；测试 VPN 重启后仍显示已连接；暂停并恢复 WiFi Mic 待机后再次显示“待机中 · 已连接 / 按需待机（未占麦）”。没有启动录音。未验证实际音频帧、独立 UDP nonce、mDNS、IPv6 LAN；接收端日志无新的逐包记录，不能以 UI 状态替代全部 UDP 数据面。
- **R02/R06 蜂窝 Google 页面 PASS 两轮**：关闭手机 Wi-Fi 后，一次 VPN 网络切换及一次 VPN 停止、应用 force-stop 后冷启动，Chrome 均实际显示 Google 首页文本而非空白/错误页。第一轮聚合 proxy TCP dial ok=9、err=0；第二轮 ok=8、err=0、proxy TCP relay ok=1、DNS SERVFAIL=0。聚合计数不是逐请求出口证明，未做对端访问日志核对。
- **R06 部分 PASS**：USB 在 Wi-Fi 切换期间保持连接；VPN 启停、冷启动、Wi-Fi 恢复后 IPv4 LAN HTTP 返回通过。最终 Wi-Fi 开、测试 VPN 关、亮屏 30 分钟（原值）、WiFi Mic 原待机状态恢复；临时 HTTP 服务停止。原版应用及网关未修改。
- **R03 独立探针 NOT RUN**：本地自签测试 APK 被 ColorOS 安装流程拒绝（Failure [-99]），未安装；未降低系统安全设置。现有浏览器与 WiFi Mic 作为部分替代证据。全部核心开关真机组合、可控 LAN UDP/IPv6、DNS 失效情形、性能/耗电、跨设备恢复仍待验。
- 上午用户故障未稳定复现，原因未查明；当前验证只证明上述具体场景，整体产品验收仍开放。无代码修复、无提交或推送。

## 2026-12-21 12:35–12:41 根因复现与第一次修复
- **确认缺陷 A (R05/R06)：切网重建 Go engine 时清空 FakeIP 映射。** 原 APK 的同一域名原本通过 HTTPS 返回 200；Wi-Fi→蜂窝重载后，显式重复使用旧 FakeIP 和普通系统 DNS 请求均失败（TLS connect error），聚合日志出现 TCP reject；直接向 VPN DNS 请求新的 A 记录后，使用新地址访问同一 HTTPS 端点返回 200。说明客户端缓存仍指向已消失的映射，属于已复现的问题，不等同于上午所有问题的根因。
- 修复：仅独立 core 的已激活会话自动重载时显式交接 FakeIP 映射池（相同 FakeIP 模式与 TTL）；连接、真实 DNS 解析器、规则、outbound 全部重建。手动停止/开始不交接；失败重载 finally 清掉未消费的交接。未知或过期地址继续 fail-closed，禁止把 FakeIP 当公网真实地址拨号。
- 回归：新的 Go 用例检验有效缓存跨重载、按新规则重新决策、过期和普通冷启动拒绝；Android controller 验证交接仅出现在 reload，失败时清理。全量 host regression.sh --full PASS（官方 Xray MUX fixture、全真机矩阵、性能及备份未运行）。ARM64 APK SHA256 `d9af2cd209d0fb19a3faab7e660721afd8d7b6d21eedfdcf41dab4af10aaa0ec`，USB 安装后 SHA256 一致。
- 新增可重复真机命令 `python3 direct-core/checks/device-probe/fakeip_handover.py --adb <adb> --port <USB adb port> --serial <USB serial> --allow-wifi-switch`，须已启用独立测试 VPN 与 FakeIP、连接 USB/Wi-Fi，明确授权网络切换；测试自动恢复 Wi-Fi。新 APK：BASELINE PASS；WIFI→CELLULAR cached/normal/fresh PASS、mapping_stable=True；CELLULAR→WIFI cached/fresh PASS、mapping_stable=True。测试结束 Wi-Fi 开、VPN 关。
- **确认缺陷 B (R04/R05)：家庭网关与手机相同 FakeIP 地址空间。** 本地 DAE 文档显示 `198.18.0.0/15`；Mac 正常 DNS 实际返回该网段；独立内核、原 Xray 默认也都是这一段。真机 VPN off 使用网关旧 FakeIP HTTPS 200；VPN on 继续使用同一地址 TLS 失败/HTTP 000；通过手机新 DNS 再解析 HTTPS 200。尚未修复此跨 DNS 命名空间故障。原 Xray 在 FakeDNS 开启时自动联动嗅探，独立内核未知映射目前拒绝。不能把未知网关 FakeIP 直接转发为真实 IP，不能假定 198.19/16 与网关声明的 /15 不重叠；也不能保证清理其他 app 自有 DNS 缓存。后续必须验证池隔离、完整 DNS 接管及安全的旧缓存恢复边界。禁止改动生产网关。用户报告的 WiFi Mic 实际音频失败仍未确定根因。

## 2026-12-21 12:45 业主追加的 DNS 数据面约束
- **直连优先保持正常网络：** 明确 DIRECT 的域名返回真实 A/AAAA；只有需要代理的域名才分配 FakeIP。家庭局域网、国内网站与游戏必须在 VPN 开、关、重启、切换 Wi-Fi/蜂窝时不受 FakeIP 影响。
- 源码核对：目前 `route/dns.go:handleDNSQueryContext` 在 FakeIP 开启时给所有非拒绝 A/AAAA 分配 FakeIP，包括 DIRECT；`TestDNSInterceptionUDPAndTCP` 等旧用例把直连 FakeIP 当作预期。此与本次约束冲突，不能继续沿用旧验收。
- 端口/协议条件导致 DNS 阶段无法确定最终出口时，不得误判成纯 DIRECT；真实 IP 返回后仍需保持首条适用规则语义、共享 CDN 歧义处理，以及 IP-CIDR/GeoIP/域名的正确优先级。上游返回合成地址不得当真实直连地址交付。独立 VPN 自己的有效映射与上游网关的映射必须明确区分。
- 启停需释放当前 VPN 接口、连接、真实 DNS 状态和 FakeIP 映射；同一次会话切网重载仅保留仍有效的合成映射（已修复），其他状态重建。Android 新网络可重建系统网络上下文，但不得声称能清除第三方应用进程内缓存。任何旧合成地址都不能直接作为真实目标拨号。
- 后续先写回归：明确 DIRECT A/AAAA 为可验证真实地址（含本地名、公共直连名）、明确 PROXY A/AAAA 为合成地址、REJECT 无外连、混合条件不误判、共享 IP/规则顺序、上游合成地址拒绝、关闭后正常局域网与国内网络、网关旧 FakeIP 开 VPN 时的安全恢复。再调整 DNS 与规则数据面。不得修改家庭网关。

## 2026-12-21 12:48–12:52 混合 DNS 直连返回真实 IP 修复
- 红灯实证：新增受控 A/AAAA DNS 测试，旧代码对明确 DIRECT 返回 198.18 地址而不是模拟真实 IP。
- 修复：只有无歧义 DIRECT 才向直连上游询问真实 A/AAAA，明确代理及需保留域名身份的混合条件继续 FakeIP，域名拒绝不外查。保持端口/协议条件与首条匹配；通用 UDP/443 拒绝仍在连接阶段执行。直连真实 DNS 路由提示按 TTL 保存，仅同一会话切网继承，真实解析器与连接重建；手动关闭后清理。共享真实 IP 仅在所有观察均为明确 DIRECT 时使用保守的最后规则顺序，不得绕过较早 IP 限制。上游合成地址拒绝作为真实直连地址。
- 自动化：新增 `route/hybrid_dns_test.go`，直连双栈真实 IP、代理双栈合成、拒绝、混合端口规则、通用 UDP 限制、上游合成地址拒绝、共享 IP 与前置 IP 拒绝、同会话切网与普通重启的路由提示测试通过。旧 FakeIP 包测试明确改为代理域名；不是删除直连断言，新增测试已覆盖新合同。完整 `regression.sh --full` host PASS（官方 Xray MUX fixture、未运行的完整设备矩阵及性能/备份仍 NOT RUN）。
- 安装 APK SHA256 `f9ecb2b6c03c0e290f4d0be30497f394a2b44f65ada85b0e2fc375d4372ed9c5` 与本地相同；未更改现有分流规则、节点或原版 app。
- 真机 USB 默认分流：alidns.com A 真实 IPv4 / HTTPS 200；www.baidu.com A 真实 IPv4 / HTTPS 200；两者 AAAA 上游 NODATA（不是合成，未验证实际 IPv6 HTTPS）；www.google.com A/AAAA 合成 / HTTPS 200。关闭 VPN 后直接复用两者此前真实 IPv4，各返回 200。另再次运行 FakeIP 切网回归，Wi-Fi→蜂窝 cached/normal/fresh PASS 且映射稳定，蜂窝→Wi-Fi cached/fresh PASS 且映射稳定。
- 自动化真机 DNS 脚本：`python3 direct-core/checks/device-probe/hybrid_dns_device.py --adb <adb> --port <USB port> --serial <USB serial> --direct-domain alidns.com --direct-domain www.baidu.com --proxy-domain www.google.com`，要求相同独立 VPN 与相同规则启用。验证 A/AAAA 类型和 HTTPS，非零 HTTP 不等同出口服务端逐请求证明。手机 Wi-Fi 恢复开、测试 VPN 关，亮屏原 30 分钟。
- 不宣称解决所有场景：家庭网关与手机的代理 FakeIP 地址池重叠仍未修复；从 VPN 关闭态携带网关旧合成地址开启 VPN 仍需安全恢复方案。未验证游戏实际 UDP 或 WiFi Mic 音频帧；此前 LAN TCP/WiFi Mic 待机验证不是最新版全量数据面证明。原网关未修改。

## 2026-12-21 12:59–13:02 启停与 Wi-Fi 自动暂停验收边界
- 业主明确不要求为家庭网关与手机的 FakeIP 池重叠专门实现跨命名空间旧地址兼容；优先正常启停清理与 DNS 重新解析。其他应用持有旧代理地址不作为必须支持的强制地址测试，但正常访问路径不得回归。保留已复现的旧地址故障证据，不修改家庭网关。
- Wi-Fi 自动暂停是核心功能，必须和独立内核的启停一致。代码核对：主界面启动有配置时 arm 守护；守护服务以可信 SSID 判定，通过 LauncherManager 启停统一 VPN 服务，独立路径 stopCoreLoop + 清空快照 + close TUN，离开后重新读取已选择配置启动；用户手动停止 disarm，未知 SSID 保持现状。策略 JVM 用例已通过。
- 设备实际测试版目前自动暂停关闭、配置名单为空，精确位置权限未授予，因而无法在不改变设备隐私授权的前提下完成真实 SSID 暂停/恢复回归。已向业主请求仅测试版的临时授权，得到许可前不改权限与名单。最初普通启停循环未执行到 VPN ON（UI 实际在设置页），不是内核启动失败；OFF 基线常规 Google/百度/alidns 三站均 200。
- 13:02 日常启停复测 **PASS**：使用同一新 APK（`f9ecb2...`），Wi-Fi 保持连家中网关，未强制 `--resolve`、未清手工 DNS 缓存。VPN OFF→ON→OFF，Google 每次 HTTP 200，合成地址从网关映射切到手机映射、再回到网关映射；百度、alidns.com 全三阶段 HTTP 200 且为真实 IPv4。已确认 Android 正常网络 DNS 随接口建立/撤销切换，不能推广为所有第三方 app 自有缓存清理。按业主决策，无需单独实现强制旧地址跨内核识别。结束时测试 VPN 关、Wi-Fi 开、未修改守护配置。

## 2026-12-21 13:07 Wi-Fi 自动暂停真机验收
- 用户手动启用自动暂停、授予读取 SSID 所需位置权限并添加当前可信 Wi-Fi。测试前 Wi-Fi 开、VPN 与守护未启。USB ADB，独立 APK `f9ecb2...`，未改节点、规则、可信 Wi-Fi 名单、权限或网关。
- 可信 Wi-Fi 上点击启动：守护服务运行，系统 VPN 未建立，首页“已待命 · 暂停中”；Google/百度 HTTP 200。手机 Wi-Fi 关闭后（蜂窝网络）：自动建立新 VPN，守护保持，Google/百度 HTTP 200；聚合代理 TCP 成功 5、错误 0，FakeIP 应答 9、DNS SERVFAIL 0。
- 恢复可信 Wi-Fi：守护仍运行，VPN 网络已撤销，首页显示暂停；Google 回到家庭网关 FakeIP 并 HTTP 200，百度真实 IPv4 HTTP 200。手动停止后守护和 VPN 均退出，首页未连接。Wi-Fi 开、亮屏 30 分钟，用户刚刚设置好的权限和可信名单保留。
- R06/R10 自动暂停、离网恢复、重新进入暂停、手动解除守护本轮真机通过。屏幕长时间熄灭后 OEM 后台限制、多可信 SSID、权限撤回/未知 SSID 的真机场景尚未验收。
- UI 待优化（业主明确本轮先不处理）：触发暂停的 Wi-Fi 名单除了手输名称，应支持从当前可用 Wi-Fi 列表中选择（保留权限不足的手工输入路径）。

## 2026-12-21 13:09–13:12 可信 Wi-Fi 下首页手动覆盖自动暂停
- 业主要求首页的显式操作优先于自动规则：不必进设置关闭自动暂停。原代码在守护暂停时点首页会 disarm 而不是开启，缺少手动覆盖。
- 新语义：未启动时正常 arm（可信 Wi-Fi 进入待命）；待命/暂停状态点击已有启动按钮即强制开启；守护保留，在同一 Wi-Fi 会话内不反复暂停。网络离开或切换清除临时覆盖，再应用既有 Wi-Fi 列表。运行中点停止仍彻底退出 VPN/守护。覆盖仅内存，无新规则、永久设置或节点变化，瞬时 SSID 未知不误清或开启。Android 网络回调和显式动作在同一主线程 scope 序列处理。
- 新增按钮动作以及网络变化覆盖失效测试；定向策略测试通过；`regression.sh --full` 宿主机 PASS（官方 Xray MUX fixture、未执行全真机矩阵和性能/备份验收）。
- ARM64 APK SHA256 `ff6571ab65f51ebd19f976f0bc4e72ea7d30d49f33f62cde04903702fea1f996` 与 USB 安装后相同。用户现有可信 Wi-Fi/权限保留。真机：首次正常待命、首页点击 FORCE ON、同可信 Wi-Fi 守护未误停，Google/百度 HTTP 200；切蜂窝持续运行，Google/百度 HTTP 200；返回可信 Wi-Fi 自动暂停，覆盖已重置；再次 FORCE ON、运行中手动停止，VPN 与守护皆退出。结束 Wi-Fi 开、亮屏 30 分钟。无网关修改、无提交/推送。
- 两个独立控制状态仍有区别：暂停中点击首页是强制连接，不是退出守护；若只想退出待命而不连接，可使用守护通知中的停止操作。原定当前 Wi-Fi 列表选择 UI 后续再做。

## 2026-12-21 13:18–13:22 分流页导航及核心能力盘点
- 前序修复、用例、验收记录已提交本地 `f136890b`（无 push）；本地专用 AGENTS 块按仓库约束保留未暂存。
- 分流首页仅保留当前策略与入口，核心选项、自定义规则与出口、Geo 资源、分流预览各自进入独立子页。两种返回方式回到入口，编辑数据在同一编辑会话中保留；子页滚动独立。预置选择仍使用原选择弹窗。正常规则模式不再显示 Blank/测试诊断入口；既有 Blank 模式保留退出入口，实际日志和底层隐私聚合诊断不删除。更新 FakeIP 文案：明确 DIRECT 始终返回真实 IP。
- Android 页面导航定向 JVM 用例通过；常规 `regression.sh` policy/engine/lan-fixture/Android JVM PASS，因此次仅 UI 变更未重复 native/JNI/TUN 全阶段（上次 full 已通过）。ARM64 新 APK SHA256 `7f664673eda133d8306a30860b820cf8bd3aa2838c75783cda8abfca1c277097` 与安装包一致。真实手机确认正常设置只有运行日志、四个子页均独立显示对应标题和内容、概览不重复显示，顶部和系统返回正常；未修改规则、选中节点、开关、权限。
- 核心能力缺口：目前 mapper 仅接受 TCP VLESS + REALITY（普通/Vision）；规则出口绑定是多个并列单跳，不是链。DirectCoreRules 的 proxyChainProfiles/proxyChainProfileList 与订阅前后置链明确拒绝；Go outbound 直接通过 net.Dialer 建立到节点的 TCP，没有上游出站注入。故使用普通节点作为首跳、ISP 作为第二跳尚不可用；ISP 节点如果自身是支持的 VLESS/REALITY/TCP，可直接选单跳，不等于链。SOCKS/HTTP/SS/Trojan 等 ISP 落地协议也须单独实现和验收。旧链编辑 UI 尚在，不代表新内核可执行它。
- 后续优先项：链式出口（指定首末跳、无隐式直连兜底、验证末跳出口及 DNS/UDP 能力），旧 Xray 原生库与旧业务入口物理剥离，启动阶段耗时/配置缓存/CPU/电量基准，GeoIP 独立更新和跨设备备份恢复，真机 LAN UDP/IPv6 与完整选项矩阵。已通过的基础 DNS/分流、启停、自动暂停与手动覆盖不重复实现。
