# Astra 架构评审 · V2rayNew 独立内核与 Xray 剥离

评审基线为 `codex/direct-core` 的 `6010b05457dc835d38f2ba3cc4dede5c2ad14f19`。工作树为 `/Users/lihu/git/v2rayNG/.worktrees/codex-direct-core`。输入为[需求交接](2026-12-20-v2raynew-requirements-handoff.md)与[差异分析](2026-12-20-v2raynew-requirements-gap-analysis.md)。下文以 A 表示 `V2rayNG/app`，K 表示 A 下的 `src/main/java/com/v2ray/ang`，G 表示 `direct-core/engine`，N 表示 `direct-core/native`。行号对应本次 HEAD。

## 决策建议

**可以在此分支做独立内核专版。先断开旧运行路径，马上接通最小规则闭环，再从构建和 APK 删除旧依赖。** 不需要维护两套用户规则、旧 JSON 导入或运行中切回 Xray。回退依靠独立包和旧项目。与 `codex/android-personal-fork` 的共同基点实查为 `05f0d5a1`，不是对旧分支当前安装状态的保证。此建议取代原交接中长期保留应用内兼容入口的设想，待用户确认破坏性清理范围后执行。

1. 首先冻结独立 VPN 的服务边界，消除隐式 Xray 初始化、模式漂移和旧 LAN/DNS 旁路。保持当前测试包 ID，保留显式空白配置作本地诊断。启动失败必须能看见原因。
2. 在同一条新路径交付本地逐行规则、手动多出口、集合快照、预检和预览。现有 Go 解析器、匹配器、DNS、FakeIP 和出站已能支撑。不要再做一轮协议重写或 Kotlin 规则翻译器。
3. 同步关闭不能兑现的功能及后台任务，等替代入口可用且旧符号引用归零，立即从本分支移除旧包及其构建步骤。**无需等到链式代理、全协议或功耗优胜才移除旧包**，前提是专版明确只支持已验收能力。覆盖日常主包需要另过真机和回退验收。
4. 不建议第一步删 AAR。当前启动、更新订阅、版本页和证书工具都有硬引用，先删会打断编译，无法判别是新规则故障还是旧入口失效。也不建议先做完整规则 UI，否则测试仍可能使用旧引擎或旁路，得到错误结论。

## 1. 依赖与产物实查

### 1.1 新路径的运行边界

`CoreVpnService` → `DirectCoreVpn.establishGuarded` → `CoreServiceManager.launchDirectCore` → `DirectCoreBackendController` → Java `DirectCore.startEngine` → N 的 `direct_jni.c / direct_core.c` → `direct_relay.c` 动态加载 `libdcengine.so`。G 的 `cmd/dcengine/main.go` 与 `bridge` 接收控制通道及连接 fd。C 在 HEV/lwIP 上处理 TUN，允许的普通 IP Direct 走原生套接字，53、FakeIP 和需完整判断的流经 socketpair 交 Go。无需另开本地 SOCKS/HTTP 端口，仍有数据复制。

- G 的 `go.mod` 有四个直接模块。生产代码 `outbound/client.go` 用 `sing-box/common/tls`、`sing-box/option`（v1.14.4）、`sing-vmess/vless`（b26a184b5b73）及 `sing/common/logger`、`metadata`（5dc452e537bf），DNS 用 `golang.org/x/net/dns/dnsmessage`（v0.57.0）。保留 `with_utls` 和 c-shared。完整 Xray 及 sing-box 主程序均不负责这条路径的调度。
- 实际 APK 内 `libdcengine.so` 的 Go 构建信息可读到 32 个不同 dep 模块记录，包括 metacubex/utls、sing-tun、netlink、nftables、go-nfqueue、dbus。可见导入路径为 `common/tls → sing-box/adapter → sing-tun`。传递依赖存在不能证明它启动第二个 TUN 或执行防火墙操作。未发现 xtls/xray-core。离线 Android go list 因部分模块缓存锁权限未完整成功，数量按产物模块记录，未把缺失的包图当完整清单。
- `libgojni.so` 的 Go 构建信息有 48 个 dep 记录，含 `github.com/xtls/xray-core` 676eaf66f8f0、xtls/reality、xtls/utls。这是旧完整运行时。去掉它不会自动消除新库的传递依赖。精简 sing-box 模块要另做体积、互通和维护成本评估。
- 保留 `hev-socks5-tunnel` 源码 gitlink 74a76b9、其嵌套依赖、N 的 `scripts/build-android.sh` 与 `patches/hev-direct.patch`。它们构建新 `libdirectcore.so`。根 `compile-hevtun.sh` 构建的 `libhev-socks5-tunnel.so` 和 Root 可执行文件 `libhevsockstun.so` 属于另一条路径。不能按文件名中含 hev/socks 就整树删除。

### 1.2 已有 APK 的实物证据

只读检查 A 下 `build/outputs/apk/playstore/debug/v2rayNG_2.4.7-directtest_arm64-v8a.apk`，SHA-256 为 `0169e23edede63d56e52da405673c9fe875c47b5ac6e9cbd6f0c46f43da4b91b`。与历史文档中同名包的部分摘要不同。以下只证明本地这份文件，未证明与手机安装包或 HEAD 的可复现构建相同。

| APK 条目 | 解压字节 | 来源与处理 |
|---|---:|---|
| lib/arm64-v8a/libdirectcore.so | 389928 | direct-engine.aar，保留 |
| lib/arm64-v8a/libdcengine.so | 10632744 | direct-engine.aar，保留 |
| lib/arm64-v8a/libgojni.so | 34880464 | libv2ray.aar，移除 |
| lib/arm64-v8a/libhev-socks5-tunnel.so | 362592 | A/libs/arm64-v8a 的裸库，移除 |
| assets/geoip.dat | 16427050 | libv2ray.aar，移除 |
| assets/geosite.dat | 11723643 | libv2ray.aar，移除 |
| assets/geoip-only-cn-private.dat | 70128 | libv2ray.aar，移除 |
| assets/v2ray_config.json、v2ray_config_with_tun.json | 1468、1765 | 旧模板，移除 |

表中四个 so 和三个 dat 均与对应输入逐字节一致。两个本地 AAR 各含四 ABI，APK 只核到 arm64，未见 Root 可执行文件。DEX 可见 `Lgo/Seq;`、`Llibv2ray/Libv2ray;` 和新 DirectCore 描述符。另有 custom_routing_black/global/white/white_iran/white_russia、proxy_package_name。按消费者退役清理，保留 MMKV、AndroidX、扫码、许可证等无关资产。不要把解压字节相加当下载体积或节电收益。

A/libs/direct-engine.aar SHA-256 为 `55a3c3149c8a37b0faea841b7e4a34803e9d35686199909541977500c214508a`，libv2ray.aar 为 `228e169a49c44a7f49474c8eff900201c035f2e1abe16088dfeeaee491544d20`。A/libs 无 Git 跟踪文件。A/build.gradle.kts:80–87、149–167、195 将 libs 当 JNI 目录并泛收 aar/jar。DIRECT_CORE_TEST_BUILD 控制测试入口、标志和包名，没做库隔离。当前 CI 仍下载旧库，不能依赖开发机遗留的 direct-engine.aar。

## 2. 剥离清单及 UI 可用性

下表区分直接符号依赖和依赖旧配置、服务、端口的间接消费者。K 下生产 Kotlin 直接导入 go.Seq 或 libv2ray 的入口集中在 CoreNativeManager、CoreServiceManager 和 CertificateFingerprintManager。删除实现前要连同测试、资源、Manifest、快捷入口及持久化旧开关一起核查。

| 入口及定位 | 依赖与必须做的处置 |
|---|---|
| core/CoreNativeManager.kt:31–94 | Seq.setContext、initCoreEnv、reconcileBrowserDialer、checkVersionX、measureOutboundDelay、newCoreController 均属旧 JNI。下列调用清零后移除封装。不要用捕获 LinkageError 模拟可用。 |
| core/CoreServiceManager.kt:56、77–94、173–240、377–405、447–466、604–672 | 单例字段急切创建 CoreController，serviceControl setter 在分流前初始化环境并注册 ProcessFinder，isRunning 在独立未激活时查询旧控制器，stop 无条件 reconcile。移除旧 controller、CoreCallbackHandler、ProcessFinder、startLoop/stopLoop、浏览器拨号和相应服务，保留通知、消息、网络监视。旧路径还会记录 result.content，禁用配置明文日志。 |
| core/LauncherManager.kt:103–123，service/CoreVpnService.kt:93–138、360–397，DirectCoreVpnPolicy、CoreProxyOnlyService、CoreRootService、TProxyService、root/ | 专版只进 VPN。禁用 Root、仅代理、代理共享、Root LAN、分应用、附加 HTTP 代理和旧 TUN 选择。现有 direct gate 仅抑制旧 tun2socks，成功后仍调用 RootLanSharing.startClientSharing。移除旧 Manifest 服务及 launcher 分支，拒绝遗留开关并给出清晰处理提示。 |
| MainActivity、MainScreen、SettingsActivity、TvSettingsForm、QSTileService、BootReceiver、TaskerReceiver、WifiGuardService、通知操作 | 统一通过同一服务状态及 VPN 授权入口，不允许绕过检查直接启动旧模式。Wi-Fi 守护可主动停 VPN，专版默认暂停该自动停机行为，若恢复必须明示裸网时段。桌面入口与 TV 的不可用动作一致处理。 |
| service/CoreTestService.kt:56、RealPingWorkerService.kt:107–148、SubscriptionUpdateService.kt:49、125–179，helper/MessageHelper、handler/SpeedtestManager | 两个服务都会初始化旧环境。真实测速调用 getV2rayConfig4Speedtest 和 measureOutboundDelay。保留 socketConnectTime 并标为 TCP 可达性。暂停真实代理测速、按该结果排序、自动剔除、测速驱动选优。不可将不支持、未测试写成失败并删除节点。 |
| CoreServiceManager:485–570，handler/NotificationManager:247、SpeedtestManager.getRemoteIPInfo | 旧 queryAllOutboundTrafficStats、measureDelay、经本机代理获取出口 IP。当前独立分支返回空列表或取消。可展示已验证的 TUN 总量与运行状态，隐藏分出口速率、真实延迟和公网出口，直到有独立计数及经指定出口的探测。总量、重置语义与每节点流量须分开。 |
| vm/AboutViewModel:13、CheckUpdateViewModel:30、handler/UpdateCheckerManager | 移除 getLibVersion/checkVersionX。展示 App 和实际独立引擎构建标识，不能用包名 Utils.isXray() 推断。保留应用版本查询须先处理下述下载路径及专版更新来源。 |
| handler/CertificateFingerprintManager:24–26，vm/ServerViewModel:131、ui/mobile/server/ServerHysteria2Activity:179 | 旧 fetchTlsCertSha256/fetchQuicCertSha256。暂停自动填充与不支持的证书字段，不得降低校验或把普通 TLS 指纹当 REALITY 公钥。 |
| handler/AngConfigManager:137–140、319–381，fmt/CustomFmt、CustomOutboundFmt、ServerCustomConfigActivity、vm/MainViewModel:429、658–661、MainScreen:1157、RoutingSettingActivity:264、GeneratedXrayConfigActivity:214 | 关闭完整 Xray 配置生成、最终 JSON 编辑/分享、自定义 JSON/outbound 导入，包括剪贴板、文件、分享和订阅入口。保留支持的 URI、扫码、节点分享与普通订阅。旧数据只读标记不支持，禁止批量删除或将不支持的订阅刷新成空列表。 |
| core/CoreConfigManager、CoreConfigContextBuilder、CoreOutboundBuilder、CoreRoutingRuleMapper、CoreProxyChainSupport、dto/V2rayConfig、handler/SettingsManager:178–200、272–326、442–458 | 移除旧模板、入站、Mux、分片、路由、balancer、DNS、进程匹配、传输和最终 JSON 生成路径。查清 DTO、枚举、格式化器被存储、备份和分享复用的字段再裁剪。保留 ProfileItem、SubscriptionItem、MMKV 索引、VLESS 格式化与现有 UI 样式。 |
| vm/MainViewModel:1157、UserAssetViewModel、SettingsManager.initAssets、enums/RoutingType、PerAppProxyViewModel | 移除 dat 自动复制、下载和旧路由模板初始化及资源页依赖。不要删除用户自备文件。GEOIP/GEOSITE 只有绑定对应文本集合时可用，不能宣称读旧 dat。 |
| handler/RuleSubscriptionCoordinator、RuleSubscriptionParser、vm/RoutingSettingsViewModel、DomainRulePreviewer、RoutingSettingActivity | 保留页面布局与列表操作，停止物化 Xray RulesetItem。替换为独立文本、集合 ID 和 Go 预览。旧预览的裸域名子串及 geosite 语义不适用。停用旧定时刷新、导入和回写入口。 |
| ServerGroupActivity、ServerProxyChainActivity、OutboundCatalog/OutboundPicker、CoreConfigContextBuilder:193、225–227、dto/entities/SubscriptionItem | 只开放别名到单个可用 GUID 的手选。隐藏自动组、故障转移、前后置代理、链式执行。普通 VLESS 所属订阅也可能带 prevProfile/nextProfile，不能只检查 configType，见 C5。 |
| util/HttpUtil:254、AngConfigManager:527 起、UpdateCheckerManager:34、SpeedtestManager:62、UserAssetViewModel:152、PerAppProxyViewModel:189、RoutingSettingsViewModel:217、SubscriptionUpdater | 旧环回 HTTP 端口没有服务端。节点更新当前代理请求失败后还会重新发无代理请求。所有下载明确网络策略，禁止把“通过代理”自动回退成裸连。自身已排除，普通 HTTP 客户端也不会自然被新 TUN 代理。专版可先只提供用户明确选择的直连 HTTPS 更新，要求代理的来源先禁用，待有独立出站请求接口再恢复。保留节点订阅调度前清理旧 WorkManager 任务参数。 |

## 3. 对 C1–C5 的复核及遗漏

### C1 成立，须同时处理捕获范围、DNS 和故障期

- K/service/CoreVpnService.kt:183–237、254–291 在 direct 分支也调用 configureNetworkSettings。SettingsManager.routingRulesetsBypassLan 在设置值 1 时直接为真，AppConfig:191 默认 1，自动值还会读取旧配置。IPv4 仅加 ROUTED_IP_LIST 时不覆盖全部私网。IPv6 受旧开关控制，2000::/3 和 fc00::/18 都不包含 fd00:198:18::/96。不能由静态代码断言某台设备已经漏流，未配置某族也不能推断必然旁路。
- 独立 Builder 以一次性不可变参数设置 MTU、双栈客户端地址、0.0.0.0/0 和 ::/0，显式检查两个 Fake 池、LAN、DNS 目标均在捕获范围。不要读旧 bypass、分应用、HTTP、分流或路由模板。使用新 Builder 和 establishGuarded，仅排除自身。双栈配置无法满足时拒绝激活，禁止只捕获一族却显示全局运行。
- 分清三条 DNS 路径。系统看到的 VPN DNS 当前来自 getVpnDnsServers，默认 1.1.1.1，过滤后可为空。建议使用专用隧道内 DNS 地址并检查不与客户端、Fake 池冲突。C 的 direct_hev.c:297–298、564 和 G/route/serve.go:102 对进入 TUN 的 TCP/UDP 53 强制交 Go。Direct 域名查 getDomesticDnsServers 选出的字面上游，代理业务域名交服务端。节点域名另经 DirectCoreEndpointResolver 绑定非 VPN 网络向其 DNS 发 UDP，返回一个 IP，不能把它宣传为加密 DNS。切网使旧解析结果失效。DoH、Private DNS、缓存真实 IP 不保证恢复域名，按真实 IP 和 FINAL 处理。
- **条件例外被 DNS 提前否决。** G/route/dns.go:365 附近调用 matchDomain，rules.go 传空网络和 0，conditions.go:127–132 只看无条件规则。若先有 `DOMAIN,a.test,AI,port=443,network=tcp`，再有 `DOMAIN,a.test,REJECT`，连接阶段本可放行，但 A/AAAA 可能已 REFUSED。仅当所有可能连接都被拒绝才提前拒答。保守做法是在有更早可能放行的条件规则时返回 FakeIP，连接再精确判断，绝不向上游查被拒域名。加 TCP 443、UDP 443、TCP 80 和全拒绝对照。
- **失败边界分两层。** 流握手失败应关闭该流。CoreVpnService:131–138、380–425 的启动失败则走 stopAllService 并释放 VPN，不能承诺系统全程阻断。候选失败保留有效实例，运行故障保留已建立的 TUN 并显式进入阻断/重试状态，主动停止或系统撤销另行报告。应用未接管、被杀、系统撤销后的保障需单独验证系统策略，不能用 UI 文案代替。

### C2 成立，集合正文必须与策略绑定分离

G/route/text.go:706–793 中 parseSetBody 会 resolvePolicy 远端策略，且允许仅注释集合。去掉远端名字的本机查找，保留列格式、条件和合法性检查，最终只由引用位置选择策略。顶层未知出口继续报错。禁止集合中 FINAL、嵌套、未知指令和空有效集。对无策略正则的未转义顶层逗号明确拒绝歧义，覆盖转义、分组和量词。parseSetBodies 会预解析传入的全部集合，候选只装入启用且有效的引用，不能让停用的损坏集合拖垮运行版本。统计按集合给出有效、重复、忽略、错误数，保留首次位置，禁止跨不同策略或条件去重。

RuleSubscriptions.java 是 HTTPS 候选助手，验证回调可空且异常会收敛成通用错误，不能直接当作运行版本管理器。要求上层强制验证并另存脱敏定位结果。只用本地稳定 ID 引用快照，不把带令牌的 URL 当展示名。下载来源另存，禁止规则正文触发任意自动下载。

### C3 成立，编译、预览和启动需要同一语义

DirectCore.validateConfig 仅解析 v1。DCEStart 依赖 fd，N/src/direct_core.c:264 只返回通用启动错误。给 G/route 的现有编译过程增加无副作用入口，复用 matchDomainConn、matchIPConn 的顺序与条件。为规则保留来源 ID、顶层行、集合行、策略及顺序，运行匹配与 Explain 共享同一个胜出结果。返回预期动作、别名、脱敏节点 ID 和版本，诊断按需启用。不得把预测当实际出口。

离线预检不调用 AndroidDirectCoreEndpointResolver。将规则及策略符号检查与完整拨号配置校验分开，节点域名尚未解析时显示待解析。激活时才在指定网络解析、重验最终配置并核对节点版本。当前 N/src/direct_jni.c:51–59 限 1048576 个 UTF-16 单元且用 JNI modified UTF-8，Java 下载总限 4 MiB，Go 文本 16 MiB、集合字节约束 32 MiB、展开 100000 条。下载可成功而启动失败，非 BMP 字符如旗帜也可能破坏严格 UTF-8。统一按最终序列化字节预检和启动，建议显式 UTF-8 字节数组及长度，边界测试含中文、emoji、换行转义、超限，先按最小可用上限拒绝。

### C4 成立，另有模式漂移和双层规则不一致风险

- NetworkMonitor → CoreServiceManager.reloadCore:447–480 停旧后重启，保留 fd 不等于保留 FakeIP。失败只发消息，未恢复旧实例。普通重启广播还会 stopService、延时 500 ms 后再拉起，不能用于在线规则切换。
- DirectCoreExperimentalGate 按选中 GUID 判断模式。launchCore:173–190 重新读当前选择，forceDirectCore 为真且 gateMode 为空时 blankRules 变成 false，DirectCoreConfigPlanner:28–49 会读旧规则。换节点、订阅刷新或切网后可能从空白漂到兼容映射。启动、重试、切网都应绑定同一独立快照，禁止读未提交的 UI 选择。
- runDirectCoreBlocking 通过 Future.get 等待最多 10 秒，服务回调仍可能被阻塞。cancel(true) 不能证明 native 已退出。stopCoreLoop 报停止失败后外层仍可能发成功并在 sleep(100) 后关 fd。用服务拥有的串行执行器、代号和完成确认处理启动、停止、切网及撤销。过期任务不得接管新 fd，禁止用固定延时判定释放。监测 native 意外退出，通知以真实运行状态为准。
- G/route/config.go:930–946 把部分无条件 CIDR Direct 下推 C。NativePlan 最多 253 条用户 IP，前 3 行用于表头和 Fake 池。v2 的 native reject 表示交 Go。**只换 Go 指针会使原 C Direct 继续绕过新拒绝规则。** 首版在线替换可对可变规则全部交 Go，保留 53 和 Fake 池保护，记录性能代价。后续再做 C/Go 同代同步，不能先发布任一半。direct_hev.c:306 复用 UDP 目标，必须定义已存在 TCP、UDP 目标如何排空或撤销。
- fakeip.go 的 issued 单调递增只保证单实例内不重用。重建随机起点无跨代保证。建议长生命周期引擎持有 FakeIP，规则快照可替换，反查只恢复域名，新流用新代规则。过期或未知拒绝，旧合成地址不能投到别域。跨进程重启需持久化分配进度和隔离期或等价机制，处理池耗尽和系统缓存。不能只等待 DNS TTL 就宣称所有应用缓存已消失。

### C5 成立，且普通节点也可能隐含链

DirectCoreProfileMapper.mapOutbound:237 起只接受 VLESS、REALITY、TCP、空 flow 或 Vision，拒绝不支持的传输和选项。Go outbound/client.go 明确拒绝 Vision UDP 443。除显式组和链外，旧 CoreConfigContextBuilder:225–227 还会取订阅 nextProfile、prevProfile。独立 mapper 仅看 ProfileItem，可能把带隐式链的普通节点当单跳。校验每个绑定的订阅上下文和 browserDialerMode，禁止静默缩链。需要单跳时由用户明确选独立单跳配置。

AngConfigManager.commitProfiles:300–318 每次生成 UUID。MmkvManager.saveServerProfiles:319 起只见选择替换和组保留逻辑，不能保证新绑定 GUID 稳定。策略 ID、出口别名和节点 GUID 分开保存。优先复用可靠提供方 ID，否则仅在同一订阅中唯一确定等价节点时迁移绑定。无匹配、歧义或身份变化要求重绑。P0 可先阻止会使正在绑定节点失效的覆盖更新和自动清理，不能等旧记录删完才检测。

## 4. 给 Pi 的可执行顺序

以下为后续任务边界，本次没有派发实现。先读根及 K/service、K/ui 的 AGENTS.md，保护两份未跟踪输入文档、旧项目和现有用户数据。各阶段独立验收，失败只回退本阶段改动。

### P0-A　专版只启动独立 VPN

- 改 K/core 下 LauncherManager、CoreServiceManager、DirectCoreExperimentalBackend、DirectCoreConfigPlanner，K/service 下 CoreVpnService、DirectCoreVpnPolicy、NetworkMonitor。现有 directtest 包首先只保留显式空白与独立文本两种输入，未选有效配置就拒绝，移除 COMPAT_RULES 隐式入口。先将旧初始化和关闭逻辑隔离到旧路径，专版不触发。启动前一次取配置、节点、网络及版本，后台串行执行。按 C1 生成固定双栈全捕获参数，按 C4 处理启停和网络事件。
- 验收用 JVM 假控制器捕获调用序列。覆盖初启、换 GUID、重复命令、自动重启、切网、超时后迟到、停止失败和撤销。断言 Xray 初始化、旧 HEV、Root LAN、旧规则读取均为零，fd 只关闭一次且在停止确认后。参数表覆盖旧 LAN/IPv6/HTTP 开关、空 DNS 和自排除。异常配置不产生裸连回退。真实系统路由仍待设备验收。

### P0-B　独立规则的唯一编译和预览

- 修改 G/route/{text,rules,conditions,dns,config}.go 及针对性测试，保留原语法和索引。实现 C1 条件拒绝修正、C2 集合语义、C3 编译与 Explain。通过 G/cmd/dcengine/main.go、N/src/direct_relay.{c,h}、direct_jni.c、N/android/com/v2ray/ang/directcore/DirectCore.java 接通无 TUN 预检。同步 N 的导出符号和主机 JNI 测试。禁止预检创建活动引擎、触发网络或影响现行连接。
- 验收两种语法、逆序例外、同域 TCP/UDP、无条件拒绝、远端未知策略、本地策略覆盖、纯注释、递归、错误集合行号、无效 FINAL、IPv4/IPv6、共享地址、超过 253 条 CIDR 和两万条集合。预览、合成 TUN 的实际接收端、拒绝无拨号三者对照。保留原空白配置回归。无需新增旧 JSON 功能或写第二份解析器。

### P0-C　可用的本地编辑、绑定和启动

- 在现有 RoutingSettingActivity、RoutingSettingsViewModel、OutboundPicker 和 MainScreen 入口内接入多行编辑、粘贴、集合正文、手选别名、行号错误、预览与版本状态，不重画首页。K/handler/MmkvManager 管独立命名空间，新增独立快照所有者。修改 DirectCoreProfileMapper/Planner 从绑定构建 outbounds、groups、ruleSets、ruleText。选中节点不等于所有策略的默认值。凭据只在构建时由 GUID 取出，不进规则、快照日志或 Intent。
- 同一份快照保存版本、原文、集合 ID/内容或校验过的不可变引用、启停/顺序/锁定、策略到节点绑定、DNS/MTU。草稿、待启用、最后成功、当前运行版本分离。服务进程是激活唯一写者。运行中保存仅显示待下次启动，不自动停 VPN，不显示已生效。启动前预检并完成节点解析，成功后由服务确认版本再提升最后成功指针。写入失败、启动失败和进程中断要能恢复，禁止切到任意新选中的节点。无法保证旧 FakeIP 隔离前不得把重启称为安全在线更新。
- 最小演示用两个合成 VLESS 节点，策略 AI→A、媒体→B，另有 DIRECT、REJECT、FINAL→B。交换绑定不改规则。核对重名、订阅替换、删除、隐式链和错误节点均不能误投。旧 UI 其余功能按第 2 节暂停。P0 不含远程自动刷新、热切换、测速选优、多跳、全协议和正式包覆盖。

### P0-D　完成物理剥离

- P0-A 即可并行解开第 2 节的非核心调用。P0-C 可用、所有变体无旧符号消费者、危险后台任务暂停且另包回退可用后，再移除旧控制器和依赖。A/build.gradle.kts 明列 direct-engine.aar，取消旧 JNI libs 扫描和无差别 fileTree，检查其它必需本地依赖。处理 A/src/main/AndroidManifest.xml、测试专用 manifest、资源和历史测试的旧类型。保留包 ID 和签名隔离，不卸载原 App，不触碰其数据。
- 改 .github/workflows/build.yml、test.yml 及本地构建说明，取消 AndroidLibXrayLite tag、下载和旧 HEV 缓存/compile-hevtun.sh。仅初始化新库需要的 HEV 及嵌套依赖。安装对应 Go、JDK、SDK、NDK 后以 WITH_ENGINE=1 和独立空输出目录执行 direct-core/package-android.sh，显式交付 AAR 给 Gradle。确认无其它构建消费者后再移除本分支 AndroidLibXrayLite gitlink 和 .gitmodules 对应段。根 AGENTS.md 目前要求旧 AAR 和 CI 步骤，实施前需项目所有者明确批准专版替代流程，不能悄悄改指令或修改原项目。
- 以全新目录且无旧 AAR/裸 so 的环境复现。不能靠本机删除一次旧文件来通过。验收包含所有 distribution 和声明 ABI，专测包通过不代表普通包会走独立分支。

### P0-D 的附加门槛 · 保留 GeoSite 分类数据

复核期间差异分析新增第 9 节。按晚间取舍，表中移除 dat 指最终包的交付方式。**分类能力必须保留，过渡对照数据先留存。** 旧分支与旧数据保持可回查，运行时剥离不授权删除用户资产。任何依赖分类的日常规则未能等价运行之前，不切换日常包。

- 每个启用分类用稳定 ID，例如 `geosite:google`。单独登记公开仓库、明确的 HTTPS 文件链接、固定提交或发布版本、格式、校验值与最近成功时间。首次只接一种有清晰来源且经样例验证的纯文本格式，避免直接把 protobuf dat、YAML 或带 include 的源文件传给 parseSetBody。实际来源 URL 尚未选定，不能默认某个仓库内容已经兼容。
- 下载前检查来源和授权，校验可信清单中的摘要或签名、大小、UTF-8 和非空条目，按格式区分精确、后缀、关键词、正则，无法表达的 include、属性和排除项必须拒绝或经独立转换验证。转换后的正文进现有 ruleSets，用户规则保留 GEOSITE 名称和本地出口。GEOIP 独立处理 CIDR 数据。缓存最近成功版本和上一版，失败沿用已验证缓存并显示版本。首次离线且无缓存时明确阻止引用该分类的配置启用，绝不能用空集合继续 FINAL。
- 从旧资产选覆盖自身、子域、边界误命中、例外与缺失类的脱敏样本，核对新旧分类结果和策略差异。增加离线启动、损坏缓存、回滚、大小超限和来源变更测试。若先交付仅本地集合的 P0，允许手动导入已校验快照，网络更新列 P1，明确不支持的分类。正式移除旧 dat 分发前要有独立来源、更新与恢复证据。
- 继续保留成熟协议库。历史约 54% 是特定 Direct Demo 相对 HEV + Xray 的进程 CPU 时间差。测完完整内核吞吐、延迟、CPU 时间与整机电量之后再评估依赖精简。

### P1 及以后

1. 远程订阅接 RuleSubscriptions.refresh，强制完整候选编译、来源计数、超限和故障保旧。确认下载通路、独立节点刷新事务与跨进程持久化。测试一次只替换目标集合，保留位置、启停、锁定和其它来源。
2. 在线替换时先持久化候选和恢复记录，准备新策略及节点，不改变活动版本。服务串行比对旧版本，整代发布 C/Go 决策，保留 FakeIP 身份。确认后持久化活动指针，失败恢复旧代，崩溃按最后确认版本恢复。对新增 REJECT 关闭受影响旧流和 UDP 目标，其余流是否排空给出明确策略。测试 Direct→Reject、代理 A→B、过期地址、并发刷新和切网，以及发布前后进程终止。
3. 用独立 Xray 服务端验证 REALITY/Vision、XUDP、错误认证与断网。再做真实双跳、按出口探测及计数。正式替代前验证一加双栈、DNS、两应用、切网、后台、撤销、恢复和回退，最后做同条件 ABBA/AA。不能从 APK 大小推导功耗。

## 5. 验收命令和发布阻断项

后续执行时在 G 下做 `go test -race -tags with_utls ./...`、`go vet -tags with_utls ./...`。仓库根运行 `WITH_ENGINE=1 bash direct-core/checks/check.sh`、`bash direct-core/native/scripts/run-host-tests.sh` 及针对订阅、JNI、配置代际的合成测试。构建脚本需先满足 SDK/NDK/HEV 等环境要求。Gradle 只在 V2rayNG 下用 `./gradlew --no-daemon`，先跑对应 JVM 测试，再跑 `:app:testPlaystoreDebugUnitTest :app:compilePlaystoreDebugKotlin :app:assemblePlaystoreDebug`，另跑带 `-PDIRECT_CORE_TEST_BUILD=true` 的测试变体及对应 F-Droid 任务。构建后退出，不保留常驻进程。

- 核对 runtimeClasspath、合并 Manifest、DEX 类定义和引用、ZIP 条目、每个 ABI 的 ELF 依赖和 Go build info。拒绝 libv2ray.aar、libgojni.so、libhev-socks5-tunnel.so、libhevsockstun.so、go.Seq、libv2ray.*、xtls/xray-core、旧模板及 dat 回流。检查新 JNI_OnLoad、DCEStart/Stop、预检符号、动态加载与 16 KiB 对齐。保留合法 HEV 衍生代码、第三方声明与无关 JNI。
- 安装验收另行授权后查相关进程加载库及本地监听，启动、停止、关于页、测速、更新订阅均不得加载旧库或访问遗留代理端口。对比服务版本与实际请求接收端。无旧运行时、规则生效、日常替换是三个独立结论。

**本次证据范围** 只读工作树、两份输入、源码、已有 AAR/APK、DEX、二进制构建记录及 Git 基点。未访问真实节点和网关，未运行其他 Agent。Not run — 本次限定架构评审，没有执行上述 Go、JNI、Gradle 构建或测试，也没有运行真机、模拟器、实际服务端互通或功耗试验。旧报告中的测试和用户反馈仅作历史参考。
