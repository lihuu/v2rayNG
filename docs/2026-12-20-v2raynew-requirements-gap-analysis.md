# V2rayNew 需求基准核对与差异分析（2026-12-20 晚）

## 0. 结论与范围

基准：[下午的需求交接原件（逐字复制）](2026-12-20-v2raynew-requirements-handoff.md)，SHA-256 `efc74188cb61dae3bd4628a22803bf0ea8a980660ec1d38ed9c28368d099e7ff`。

实际核对：`/Users/lihu/git/v2rayNG/.worktrees/codex-direct-core`，分支 `codex/direct-core`，HEAD `6010b05457dc835d38f2ba3cc4dede5c2ad14f19`。与 `codex/android-personal-fork` 的共同基点是 `05f0d5a1`；保留 0634ee66、7bf80560、6010b054 的后续工作。复制前工作区干净。只新增两份 docs，**没有修改代码、现有 UI、旧分支、节点配置或真机，没有提交/推送**。

总判断：独立 Go/C 内核不是空白。**逐行解析、命名出口、规则集展开、FakeIP/DNS、VLESS/REALITY/Vision、C 快路径已实现，有合成测试。最缺的是独立配置在 Android 的实际用户入口、策略绑定、订阅快照、预览及安全生效流程。** 当前 App 仅有兼容映射和独立空白模式，后者实际生成 `[Rule] / FINAL,primary`，不能验证用户希望的多条域名分流。另有 Android VPN 路由仍使用旧设置的冲突，必须先解决，避免绕过新内核。

用户晚间明确取舍：不继续追求旧 Xray JSON/规则兼容，独立模式原生使用新文本格式；保留现有 UI、旧内核及已工作的空白模式作对照，不再重构整个客户端。当前并不具备删除旧内核或把新内核设为正式默认的条件。

状态含义：**已实现**=代码存在且有对应本地证据（不代表完整真机验收）；**部分实现**=组件存在但产品闭环/真机/边界未完；**尚未实现**=当前独立模式无对应能力；**冲突**=明确与基准行为不一致，或旧路径污染独立模式，须修正/复核。以下以代码为准，不用历史文档的过期「未接入」覆盖当前事实。

## 1. 第 1 节：产品体验逐项核对

| 需求 | 状态 | 证据与缺口 |
|---|---|---|
| 免 Root，一加 13T，后台 VPN | 部分实现 | `CoreVpnService.configureVpnService` + `DirectCoreVpn.establishGuarded` 排除自身，独立 APK 已安装；用户报告关 Wi-Fi 后实际连通。持续后台、未来安装应用、多应用并发、撤销和连续启停尚无完整真机证据。 |
| 单浏览器多域名分流，多个应用同规则 | 部分实现 | Go `route/rules.go`、`serve.go` 多出口已存在；独立 App 模式固定全文 FINAL，未接入用户文本/多个出口；未做多应用和共享 CDN 真机验证。 |
| 未命中默认代理，直连/拒绝/指定出口显式配置 | 部分实现/冲突 | `text.go:resolveFinalPolicy` 限定有效代理，`serve.go` 失败关闭，不默认直连；但 Android VPN 路由层可能在进入 TUN 前绕过 LAN，见冲突 C1。 |
| 换机场只改策略绑定，规则不暴露凭据或 JSON | 部分实现 | Go groups 别名到命名出口；Android 旧 UI 已有出站选择/GUID/节点订阅，但独立文本与稳定绑定缺失，不应把旧模型直接当新规则源。 |
| UI 保留、一个常用入口，兼容路径高级设置，单次只运行一种内核 | 部分实现 | 个人 UI 基线是 05f0d5a1；新入口 `DirectCoreTestActivity` 仅测试包显式开关；`DirectCoreVpnPolicy.shouldStartHevSocksTunnel` 避免旧 HEV 同时启动，旧 Xray 保留；尚未完成正式入口统一、回退与真实切换验收。 |
| 复用 DAE/小火箭域名清单，不依赖网关/Root/eBPF | 部分实现 | Go 文字集合可复用域名/CIDR，需明确提取/转换格式，未接入真实规则订阅。用户蜂窝连通是独立于家庭 Wi-Fi 的最低可用证据。未做 MITM、Tailscale、全协议兼容（明确非目标）。 |
| 正确性优先，性能和功耗可重复测量 | 尚未验收 | 现有 7 秒构建不是性能数据；下午 HEV/Xray/Direct Demo CPU 数值不属于完整新内核。见第 6 节。 |

## 2. 第 2 节：历史锚点与当前进度

| 历史项目 | 当前判断 |
|---|---|
| RouteProbe 按 IP 排除 VPN 的实验 | 保留为历史、非独立模式默认方案。不能保证共享 CDN、重建空档或双栈。 |
| 05f0d5a1 UI 基线 | 当前分支直接继承；不得回退。原 UI、节点订阅、策略组和链式编辑器都应保留。 |
| HEV Direct Demo / 0634ee66 v1 | 已实现，作为合成及性能对照路径保留。 |
| 7bf80560 独立 v2 | 已实现；当前已由 6010b054 继续接入 App、加入逐行规则、域名节点解析、端口/网络条件与聚合诊断。 |
| 中断前交给 Pi 的逐行解析器与订阅模块 | 已找到实际产物：`route/text.go`、`rules.go`、`text_test.go` 和 `RuleSubscriptions.java`、`checks/CheckSubscriptions.java`，不是未开始。不要重新造解析器或 HTTPS 下载器。 |
| 6010b054 | 晚间完整提交；诊断记录与用户报告蜂窝连通已保存。既有不改代码原则不意味着完整产品已经交付。 |

## 3. 第 3 节：规则语言和首匹配

路径缩写：`G=direct-core/engine/route/`；`A=V2rayNG/app/src/main/java/com/v2ray/ang/`。

| 需求 | 状态 | 证据及剩余事项 |
|---|---|---|
| [Rule] / [filter_local] / 纯正文、BOM、CRLF、空行、注释 | 已实现（Go） | G`text.go:stripBOM/splitRuleLines/isIgnoredRuleLine/isRuleSectionHeader`；`TestTextConfigValidationAndErrors`、`TestTextRuleTypesOrderingAndGroups`。App 原生输入/导入缺失。 |
| DOMAIN / HOST，大小写、尾点归一化 | 已实现（Go） | G`text.go:parseTypedRule`、`config.go:normalizeDomain`，规则测试。 |
| DOMAIN-SUFFIX / HOST-SUFFIX，点分边界 | 已实现（Go） | G`rules.go:matchDomainConn`，规则测试。 |
| DOMAIN-KEYWORD / HOST-KEYWORD | 已实现（Go） | G`text.go:normalizeKeyword/parseTypedRule`。 |
| DOMAIN-REGEX / HOST-REGEX，编译和逗号 | 已实现（Go） | G`text.go:splitRuleFields/parseTypedRule`，预编译 RE2 及顶层规则行号；集合内不带策略且正则含逗号的输入仍需针对性复核。 |
| IP-CIDR、IP-CIDR6、IP6-CIDR、no-resolve | 已实现（Go） | G`text.go:parseTypedRule` 区分地址族；`rules.go` 只匹配真实 IP；没有为代理域名额外发起解析。 |
| RULE-SET，本地名称或 URL 键、引用位置策略 | 已实现（Go）/部分（App） | G`text.go:lookupSet/compileRuleText`、`TestTextRuleSetsGeoAndOuterPolicy`；URL 在内核只作本地快照键，不自动联网。App 独立模式不传 ruleSets。 |
| GEOIP/GEOSITE | 部分实现 | Go 支持本地文本 `geoip:<country>`、`geosite:<category>`，严格区分域名与 CIDR；不读 Xray dat。数据来源、转换和快照管理缺失。并非要求恢复旧 Xray 配置兼容。 |
| FINAL 唯一、末尾、合法代理 | 已实现（Go） | G`text.go:resolveFinalPolicy/compileRuleText`，拒绝 DIRECT/REJECT 兜底、缺失、重复及其后规则。App 独立模式仅生成 FINAL,primary。 |
| 严格按先后顺序、集合不自动优先、FakeIP 反查域名 | 已实现（Go） | G`rules.go:buildIndexes/matchDomainConn/matchIPConn`、`serve.go`，`TestTextRuleTypesOrderingAndGroups`、`TestFakeAddressesAreNeverOverriddenByCIDRAndUnknownRejected`。真实 App 组合验收未做。 |
| 违规输入定位来源及行号，保留上次有效配置 | 部分实现 | Go 拒绝未知规则、非法 CIDR/正则/策略、缺失集合并报行号；集合错误目前通常只有 ruleSets line，没稳定集合来源 ID；App 没有候选/已生效版本事务和 v2 无 TUN 预检 API。C2/C3/C4。 |
| ruleText、ruleSets、groups 独立输入，结构化配置内部生成 | 部分实现 | Go `config.go:parseConfig` 支持且与旧 rules/default 互斥。A`core/DirectCoreProfileMapper.kt:buildConfig` 只输出 outbounds、dns、mtu、ruleText；独立模式由 `buildBlankRulesConfig` 传空规则。没有直接用户输入、集合快照和组绑定。 |
| 端口/network/MATCH（晚间新增） | 已实现（Go） | G`conditions.go`、`text.go`、`conditions_test.go`；兼容映射仅用于保留旧路径，不要求用户用 MATCH JSON 写日常规则。不重新实现。 |

## 4. 第 4 节：节点、策略、规则集和生效闭环

| 需求 | 状态 | 证据及缺口 |
|---|---|---|
| 节点订阅独立于分流，稳定身份、重名改名删除失效 | 部分实现 | 原 App 有节点订阅和 MMKV GUID，A`handler/SubscriptionUpdater.kt`、`AngConfigManager.kt`。当前独立模式只用选中 Profile；兼容映射以 remarks 唯一性查找。不能据此证明稳定跨刷新绑定；需要验证原节点刷新策略，独立策略引用稳定身份、重名可区分，缺失时阻止生效。 |
| 手动策略选择，改绑定不改规则 | 部分实现 | 原有 `OutboundCatalog`、`OutboundPicker`、`ServerGroupActivity`；Go groups 是 alias→单个命名出口（支持中文），无嵌套/自动测速/故障转移。独立 App 持久化和成员切换未接入。自动策略后续评估。 |
| AI 服务真实双跳/ISP 落地，流媒体单跳 | 尚未实现（独立内核） | 原 UI `ServerProxyChainActivity` 与旧 Xray 链式路径保留；独立 mapper 只支持 VLESS/REALITY/TCP 节点，`outbound.Config` 不是链描述；两个命名出口不等于串联。后续按实际协议组件设计和验证，严禁静默缩链。 |
| HTTPS 手动刷新，域名/CIDR/规则行 | 部分实现 | `direct-core/native/android/.../RuleSubscriptions.java:refresh` 已有 HTTPS/读取与限额/错误页面/不可变候选及验证回调；`CheckSubscriptions.java` 合成验证。旧 App 的 `RuleSubscriptionCoordinator` / `RuleSubscriptionParser` / UI 已有，但是把域名订阅物化为旧 RulesetItem（只识别基本 DOMAIN/HOST 等，纯域名/CIDR/REGEX 不等价）。独立 App 未调用 Java helper，也不传 ruleSets。复用现有 UI 入口及下载器，不能继续把旧解析器作为独立规则来源。 |
| 本地覆盖远端策略、禁止嵌套/远端 FINAL | 部分实现/冲突 | Go 外层策略胜出，拒绝远端 FINAL/递归；但 parseSetBody 仍要求远端策略名可在本地 resolvePolicy，即使之后被覆盖。这和「远端策略由本地覆盖」在普通第三方任意策略名称场景不一致；见 C2。 |
| 显示有效、去重、忽略、错误数 | 部分实现 | 旧订阅只统计已去重域名数和 ignoredLines；Go parser 严格报错但没有产品化四项统计。独立快照需统一统计、严格错误分类，不能把坏规则行静默吞掉。 |
| 候选下载→完整编译→原子持久化→运行中生效；任何失败保留旧版 | 部分实现/冲突 | Java helper 只返回候选、validator 可选；Go parseSetBody 对仅注释集合允许 0 条，需应用有效数据门禁。旧 coordinator 两次 MMKV 写入、失败尝试恢复，并非独立模式原子事务。现有 `CoreServiceManager.reloadCore` 是先停旧实例再启动，不提供无损拒绝候选和回滚；见 C3/C4。 |
| 保留规则位置/启停/锁定/出口/其它订阅，重启仍有效 | 部分实现 | 旧 coordinator 有保留位置与字段、MMKV 存取和回归测试；Go snapshot helper 保留非刷新集合，独立模式缺少一份可持久化的版本化完整状态、重启/活动版本确认。 |
| 预览来源、命中行、策略、预计出口 | 尚未实现（独立内核产品） | Go ordered rule 有内部顺序，但无面向 App 的统一 explain/preview API（未找到返回来源/行/命中链的接口）。旧 UI 规则列表不等价。应复用同一个编译器与决策逻辑，不另写一套路由器。 |
| 真实连通诊断、目标出口、失败行为、隐私 | 部分实现 | `DirectCoreDiag` 聚合默认关闭，调试包可开，统计 DNS、路由、代理拨号/转发、失败分类，不含域名/凭据；不能判定具体连接的命中行与出口链，短时定向诊断及独立服务端观测缺失。 |

## 5. 第 5 节：独立内核及 FakeIP/DNS

| 需求 | 状态 | 证据及缺口 |
|---|---|---|
| VpnService TUN、自排除、HEV/lwIP、C 明文 IP 快路径、socketpair Go | 已实现（组件）/部分（设备） | `native/src/direct_relay.c`、`direct_jni.c`、`DirectCoreVpn.java`、`CoreVpnService.kt`；原生/回环/JNI 测试已有。独立模式的有效 TUN 路由范围有 C1。Direct 仍经过 TUN，不是系统绕路。 |
| Go TCP/UDP 53 DNS，A/AAAA FakeIP | 已实现（Go） | G`dns.go:handleDNSQuery/serveDNSTCP/serveDNSUDP`（后两者在 serve.go）；`TestDNSInterceptionUDPAndTCP`、并发、双栈测试。代理前的 DNS 拦截是否覆盖 Android 全配置需验证，由 TUN 路由/DNS 层保证。 |
| FakeIP 双向、地址池、TTL、失效和拒绝 | 已实现（Go）/部分（生命周期） | G`fakeip.go`：198.18.0.0/15、fd00:198:18::/96，4096 活跃、131072 生命周期槽位（到达上限 fail-closed），同一生命周期不将过期地址分给别的域，重启随机起点，不持久化；有过期、容量、并发、未知地址测试。网络重载/进程重启后缓存地址碰撞及断流待验证/设计，不可把未知 FakeIP 变成普通 IP 直连。 |
| 代理目标保留域名远端解析；Direct 仅配置上游 DNS | 已实现（Go）/部分（App） | G`serve.go:dialDirectDomain`、`dns.go:directResolver`：超时、ID/问题校验、CNAME、缓存、UDP 截断 TCP，无系统 DNS fallback。App 选旧 domesticDns 中首个字面地址，其配置归属、VPN DNS 指向、IPv6、DoH/缓存身份边界需独立定义与验收。 |
| 拒绝、未知/过期 FakeIP、代理失败均不直连 | 已实现（Go）/冲突（系统路由） | G`serve.go` 及失败关闭测试，前提是流量进入 TUN；OS 绕过的地址/族不能由 Go 拒绝。C1。 |
| 加密 DNS/缓存/真实 IP 识别边界 | 部分实现 | README 已明示，不主动嗅探/劫持 DoH；真实 IP 仅按 IP/default，无保证按域名。需要 UI 明示并测 Android Private DNS、Chrome DoH 和缓存真实 IP，不虚报域名恢复。 |
| VLESS TCP+REALITY+Vision、无 Vision、XUDP、成熟依赖 | 已实现（Go）/部分（互通） | `engine/outbound/client.go`、`client_test.go` 和 go.mod 复用 sing-box/common/tls、sing-vmess；`TestDialTCPVisionDomainEchoBidirectional`、`TestDialTCPBareRealityDefaultChrome`、`TestDialUDPXUDPBareReality/Vision`、错误凭据测试；同协议库回环非独立 Xray 服务端。 |
| 节点服务器域名 | 部分实现（晚间完成适配） | Go 仍只接收字面 IP，A`core/DirectCoreEndpointResolver.kt`、`DirectCoreProfileMapper.kt` 在非 VPN 网络解析节点域名并保留 SNI，测试覆盖；未完成实际网络转换和 DNS 故障验收。无须为了支持域名重写 Go 出站。 |
| Vision UDP 443、其它 UDP/XUDP | 部分实现 | 明确拒绝 Vision UDP443，无直连降级；同域 TCP443 可回退，合成测试通过，不能证明 Chrome 真机错误唯一原因或真实 UDP 服务端互通。 |
| 大规则集及 C 快路径不丢规则 | 已实现（Go）/部分（性能） | G`text.go:MaxTextRules` 100000 展开、16MiB ruleText/32MiB ruleSets；`TestTextLargeRuleSetsAndNativePlanCap` 20k 域名 + 20k CIDR，NativePlan 256 行含头和 2 条 FakeIP，最多 253 条 CIDR；未下放部分 Go 判定。真实大集合启动/内存/吞吐未知。旧 JSON 上限不同，不再扩展旧配置。 |
| IP 排除 VPN 实验默认关闭 | 冲突 | 当前 App 默认 bypassLan=1，使用旧路线列表，其部分私网地址从 TUN 排除，不能当作新内核 Direct；见 C1。 |

## 6. 明确冲突与待设计决策（按优先级）

**C1 · P0：独立模式 VPN 边界尚未隔离。** A`service/CoreVpnService.kt:configureNetworkSettings` 不区分内核模式，共用 `SettingsManager.routingRulesetsBypassLan()` 和旧 DNS/IPv6 配置。A`AppConfig.kt` 的 DEFAULT_VPN_BYPASS_LAN="1"，自动模式亦读取旧规则。绕过 LAN 时 IPv4 不捕获 10/8、172.16/12、192.168/16 等；IPv6 路由只加 2000::/3、fc00::/18，不能覆盖 fd00:198:18::/96（FakeIPv6 池）；IPv6 未启用时也须明确其处理/阻断策略。由此「空白规则完全独立」「未命中全代理」「显式 Direct/Reject」只在已进入 TUN 的流量成立，并不保证整个 VPN 范围。不能声称当前用户实际发生泄漏（未实测其设置）；**下一步将独立模式的 TUN 捕获边界、双栈/FakeIP 路由、DNS 入口和自身排除定义清楚，再通过合成与真机验证；旧路径保持原样**。不自动改变既有系统网关或开启 IP 排除实验。

**C2 · P0/P1：规则集本地策略覆盖与实际解析不一致。** G`text.go:parseSetBody` 对远端策略先 `resolvePolicy`，测试甚至明确要求陌生名字报错；外层策略虽胜出，常见第三方规则文件只要带未绑定的策略名就无法导入。基准要求本地绑定控制出口。定义远端策略列只作不可信元数据（不得改变出口）；按语法校验且不要求远端策略与本地同名，仍严拒 FINAL/递归和非法规则。补测试。另，只有注释/节标题的集合可在当前 Go 解析返回 0 条；下载 helper 仅检查正文非空等，必须增加有效条目大于零/明确允许空集合的政策，默认刷空失败保留旧快照。

**C3 · P0：产品预检缺乏 v2 编译入口。** `DirectCore.validateConfig` 是 v1 native 文本校验（CheckBridge.java）；当前 v2 编译发生在 `startEngine`。复用 `route.New` 的校验/编译逻辑提供无设备、无真实拨号的预检和预览入口；不要另写 Kotlin 解析器，避免预览与真正运行不相符。错误输出需能定位集合标识及行，避免泄漏内容。

**C4 · P0/P1：原子配置与 FakeIP 生命周期。** `reloadCore` 先停止正在运行的实例再启动，新实例有新 FakeIP 池；失败没有旧实例事务恢复。规则更新须先完整候选验证/原子存储，再安全生效，同时明确已存在连接和 DNS 缓存的处理。不能把下载成功等同生效，不能在切换期间由系统漏走；不在此文档阶段擅定具体热更新实现。优先评审同实例规则集替换与重启恢复的取舍，保证旧 FakeIP 不被映射到错误域名。

**C5 · P1：旧 UI 能配置链/策略不等于新内核支持。** `DirectCoreProfileMapper.mapOutbound` 明确只接受 VLESS + REALITY/TCP、合法 flow，旧 custom/policygroup/chain/其它协议显式不支持。新模式入口应明确能力和失效原因，不偷偷退回其它出口或旧内核；用户手动切回旧内核的能力保留。

**C6 · 文档口径统一：** 交接原文记录「尚未接入 App」「节点字面 IP」，均属于历史。现有 App 接入及非 VPN 网络域名解析已经完成，Go 内核自身仍字面 IP。历史 `direct-core-v2.md` 一处 NativePlan 写 254 条，当前代码/测试/route README 为 253（256 总行数含 3 条头/池）；后续以代码为准，不借此改历史原文。

## 7. 第 6 节：验收差距与本次独立复查

| 原验收序号 | 当前状态 | 尚须提供的证据 |
|---|---|---|
| 1 两风格、规则换序、预览及真实连接一致 | 部分 | Go 合成规则顺序与别名通过；未从 Android 原生文本入口导入，也无预览/真实实际出口。 |
| 2 两 App、多域、共享 CDN、A/AAAA、拒绝无外连 | 部分 | FakeIP TCP/UDP DNS、IPv4/IPv6、unknown、CIDR 不覆盖合成地址的单测和合成 TUN 已有。Android 完整 TUN 边界、多 App 同一域及同 IP 不同域、拒绝零外连未验证。 |
| 3 规则集坏响应、节点失效、重启、改绑 | 部分 | helper 候选与旧 UI 刷新测试存在；缺少独立 App 完整快照/内核实际生效、失败不污染、重启/改绑真实验证。 |
| 4 独立 Xray 服务端、TCP/Vision/XUDP、错误凭据/断网、单跳及 ISP 链 | 部分 | 本地共用协议库测试及用户报告蜂窝单跳连接成功；未独立确证真实 Xray 服务端/实际出口链/断网失败不漏；新内核无链式出口。 |
| 5 Wi-Fi/蜂窝、熄屏后台、撤销/重复启停、兼容回退 | 部分 | 一加 13T 独立包成功启动、用户报告离开 Wi-Fi 后可连接；不是切网/后台/撤销/重复/回退完整验收。 |
| 性能 CPU、吞吐、唤醒、失败率、电量 ABBA / AA | 尚未验收 | 历史局域网 300 MiB / 5 MiB/s 的 HEV+Xray 18.72、原生 Xray TUN 44.07、Direct Demo 8.70 CPU 秒/GiB 仅参考。完整独立内核没有可比数据；按原件第 6 节分空闲、Direct、单跳、链、UDP、设备网络与温度，独立性能测量。不能从合成测试或 Google 首次加载推断耗电。 |

本次（交接核对）实验：在当前 HEAD 下执行
```
cd direct-core/engine
GOPROXY=off GOSUMDB=off go test -tags with_utls -count=1 ./route ./bridge ./outbound
```
首次受 sandbox 限制，回环 bind operation not permitted，非代码失败；获本地回环权限后重新执行，route 0.571s、bridge 1.750s、outbound 0.454s 全通过。没有外网业务、真实节点或手机操作。历史 JNI/C 及四 ABI、Android JVM 316 项、真实 TUN 合成证据见 [direct-core-v2.md](direct-core-v2.md)，本次没有重新执行所有历史测试；晚间用户亲自确认蜂窝连通仅作为最低功能里程碑。

## 8. 后续开发建议（顺序，不是已获批准的实施内容）

1. **P0：先闭合独立规则最小产品。** 保留原 UI 和空白试验路径。使用现有 App 节点数据和 UI 组件、独立版本化配置，以文本规则 + 集合快照 + 稳定策略绑定生成既有 v2 JSON。规则页直接可复制、粘贴、编辑，节点密钥不进入规则。以 Go 为唯一语义源，提供候选验证和预览；处理 C1 与有效版本切换（C3/C4）。首先完成两风格规则、默认代理、DIRECT/REJECT、手动多命名出口，验证首条匹配及拒绝无外连。禁止重写已有 parser/FakeIP。
2. **P1：规则订阅和策略绑定闭环。** 复用 Java HTTPS 快照助手及旧页面视觉与操作，独立于旧 RulesetItem。补 C2、严格统计、稳定 ID、有效候选原子提交、在用版本和重启验证；绑定变更不重写规则。导入 GEO 数据仅支持定义好的文本格式，不恢复旧 Xray dat/JSON 兼容。重点评审规则更新与 DNS/FakeIP 生命周期。
3. **P2：出站功能和独立互通。** 先独立 Xray 服务端测单跳、认证错误、UDP/XUDP、切网 fail-closed，再评审并实现真实多跳（机场→ISP）及必要协议，不能在未形成链的情况下标为通过。
4. **P3：Android 全量验收及性能。** 多应用（包括后安装）、共享 CDN、A/AAAA、Private DNS/DoH、后台熄屏/切网/撤销/启停/回退；同设备、网络、负载 ABBA/AA 评估。原内核保留作对照，只有达到功能和可靠性门槛才进一步讨论删除。
5. 架构评审建议：Astra/Ultra 独立审查 P0/P1 的 TUN/DNS 边界、规则语义/预览一致性、候选提交与 FakeIP 重载机制；之后再由 Pi 实现明确任务。不是重起项目、不是从旧分支覆盖，也不是继续旧配置迁移。本次尚未派发实现或评审。


## 9. 晚间补充决策（22:00–22:04）

- GeoSite 分类域名数据确实需要保留；用户希望通过公开仓库的规则源链接独立更新、本地缓存，而非强制把旧 Xray dat 打包进 APK。剥离 Xray 运行时与保留分类数据是两个独立问题。保留旧数据作为过渡对照；具体源、格式、版本、完整性与初始/失败缓存策略须明确，不能静默空集合。
- 暂时保持成熟协议库（含已有 REALITY/VLESS 组件）及当前技术方案；不因传递依赖表看起来庞大就自行重写协议。先测完整内核吞吐、延迟、CPU 时间及真实耗电，再评估精简依赖收益。
- 历史 Direct Demo CPU 时间相对 HEV+Xray 下降约 54%，这是特定直连实验的 CPU 指标，不是完整新内核相对旧内核的电量消耗结论。
- 旧 Xray 运行时是否以及何时剥离以 Astra 架构审查结果和明确的功能保护/打包门槛为准，现阶段不因讨论直接删除既有组件。
