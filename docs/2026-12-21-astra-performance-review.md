# Astra · direct-core 架构与性能复核（2026-12-21）

**保留本轮索引优化和启动去重。下一轮先补启动失败与切网的一致性证据、复现 XUDP 间歇超时，同时测真实启动耗时。暂缓持久化编译缓存、协议重写和进一步压缩常驻堆。** 低速结果还不足以决定数据面优化方向。旧 Xray 可以开始隔离外围调用，物理移除单独做构建对照。省电是产品目标，必须有独立的断电实验。

基线为 `/Users/lihu/git/v2rayNG/.worktrees/codex-direct-core`，`codex/direct-core`，HEAD `5d189e18` 加评审时所有未提交和未跟踪的有效实现。仅用 HEAD 无法复现本轮，特别是 SS、链路、内存门限和 UI 测试。K 表示 `V2rayNG/app/src/main/java/com/v2ray/ang`，G 表示 `direct-core/engine`。本次只读核查，不把历史通过写作本轮重跑。

依据[需求](2026-12-20-v2raynew-requirements-handoff.md)、[前次架构评审](2026-12-20-astra-architecture-review.md)、[差异分析](2026-12-20-v2raynew-requirements-gap-analysis.md)、[产品范围](2026-12-21-direct-core-product-scope.md)、[回归门禁](direct-core-regression-gate.md)、[首轮基准](2026-12-21-direct-core-resource-benchmark.md)、[内存定位](2026-12-21-direct-core-memory-diagnosis.md)和[优化复测](2026-12-21-direct-core-memory-optimization.md)。新产品范围和门禁后续实证优先。早期“未接入、只有空白规则、不支持链、关闭 Wi-Fi 守护”等判断不能继续套用。

## 1. 实测能支持什么

历史数据在下表按口径重算。只读核对本地 arm64 directtest APK 的 SHA-256 为 `9b4609dcd0810958831271cc3b63d56433655aaac0edddd307d505ec4ec333dc`，与优化记录一致。不能据此证明未提交源码与该 APK 每个字节对应，亦未核实当前手机状态。

| 指标 | 历史对照 | 判断 |
|---|---|---|
| 108260 行宿主 Go，GC 后存活 | 76.5 → 16.1 MiB，下降约 79% | 对象布局优化证据强。单次总分配 336.7 → 96.5 MiB，下降约 71%。两次模拟合计 673.4 → 193.0 MiB。193 不能当作新启动峰值或单次分配 |
| VPN 启动约 5/25/60 秒 PSS | 337.9/241.8/243.9 → 186.2/146.5/142.4 MiB | 60 秒下降 41.6%。对照 136.2 是前轮旧版，原分类实验节点不同。差 6.2 MiB 不能作同期等效性证明。Unknown 141.2 → 45.9 不能全归给 Go |
| 传输后 VPN PSS | 新内核跨轮 307.5 → 167.9 MiB，下降 45.4%。同期旧 135.3 | 当前仍高 32.6 MiB，约 24%。同期全 App 278.0 对 259.2，含 swap 320.1 对 318.6。分开报告，不能据此认定内存无压力，也不能归因泄漏 |
| 复测传输 CPU 秒，新/旧 | VPN 0.40/0.41，全 App 0.775/0.670 | VPN 差 0.01 秒，约一个 100 Hz tick。全 App 新高约 15.7%，非 VPN 差额约 0.115 秒，先分进程找原因。不能宣称更省 CPU |
| 20 秒空闲 VPN CPU 秒 | 首轮新/旧 0.22/0.30，复测 0.22/0.61 | 新均值相同，旧基线翻倍。不能拿后一轮计算确定的省电收益 |
| 保存耗时 | 旧记录无修改 47 ms、换序保存 357 ms、恢复 284 ms | 属于此前版本的编辑操作；没有覆盖服务启动、TUN、端点解析、握手和首个有效请求 |

**可比性。** 历史 ABBA 在同一一加 13T、蜂窝、同节点与出口、两个 2.4.7 debug 测试包上做 12 MiB、1 MiB/s、HTTP 206 下载，检查路由、PID 和 starttime。能反映两种现有配置的短负载成本。旧为 fdroid.policytest 的 Xray + HEV，并非 Xray 原生 TUN 或正式包。分发变体、规则规模、运行开关、缓存温度、日志、进程组成及无线调度都可能不同。每组仅两次，ABBA 不能消除中间两轮共享热缓存、无线尾耗和非线性漂移。新旧优化前后也非同一组随机配对。USB 充电且亮屏。12 秒样本中包含基础空闲成本，不宜外推 GiB、高速极限或续航。历史 Direct Demo 去掉代理加密与 Xray 的 CPU 降幅不能借给完整新内核。

## 2. P0 · 正确性和测量阻断项

### P0.1 启动只编译一次的安全边界（R01、R05、R06、R07、R09）

**静态结论为正常路径仍严格拒绝无效配置。不能扩大为系统级断网保护，超时及重载后的状态一致性仍需验收。**

1. K/service/CoreVpnService.handleIndependentTestStart 读 pending 或 lastSuccessful。DirectCoreConfigPlanner.prepareRuleSession → DirectCoreRuleEngine.prepareCandidate 重验 MTU、DNS、绑定、链、GeoSite 引用和预检形状 JSON 大小。保存 validateCandidate 和预览仍调用 inspector。准备阶段不再调 native preflight。buildIndependent → buildActivationConfig 再次 planGeoSite，使用冻结节点和解析后的实际地址创建最终 JSON。删除了一次 Go 编译，仍有两次 Kotlin 配置构建和 provider 路径。DirectCoreRulesTest:939–950 明确断言 provider 再调用一次，不能直接推算每次都重新做完整磁盘散列。
2. N 即 direct-core/native。N/src/direct_jni.c 有 1 MiB 入参门限。direct_core_start_engine 校验受保护 fd，经 direct_relay_begin → DCEStart → bridge.Start → G/cmd/dcengine.newRouteEngine → route.New → parseConfigOptions(input,false)。预检才允许 pending。G/route/config.go:537–577 重读受限普通文件，对同一批字节验 SHA-256 和 UTF-8 后解析，核对图、出口和规则，再生成 NativePlan，C 解析后才启动 HEV。未见失败转 DIRECT 或调用旧 Xray 的分支。保留最终校验，严禁凭版本号跳过。
3. DirectCoreIndependentController.start 在 backend.start 成功后写 activeSnapshot。CoreServiceManager:405–419 成功才 recordActivationSuccess，持久化失败尝试停机。服务失败经 stopIndependentTestService，停止失败保留 fd，正常停止释放。此时普通系统流量可能恢复到物理网络。用户选择暂停、系统撤销、启动失败、运行中代理拨号失败必须呈现不同状态。不要承诺 VPN 不存在时仍能由本程序拦截。
4. **测试缺口。** DirectCoreRulesTest:619–621 检查保存时的 fake inspector 计数。准备调用没有把这个 spy 注入 JNI，因此单靠它不能证明底层只编译一次。给实际 native start、Preflight、parseConfigOptions 加测试计数和启动代号。预先保存后清零，一次有效启动要求 start=1、allowPending=false 编译=1、预检=0。预拒绝允许 0 次。分别构造保存后文件换字节、缺文件、无效规则、缺成员、端点失败、最终 JSON 超限、C 计划失败、持久化失败。必须无错误代成功通知、无无效 working engine、无新 lastSuccessful、无旧内核或直连补救。验证损坏 pending 与确实没有 pending 的行为可区分，不能无提示误用旧策略。
5. **超时竞态。** 服务回调仍同步执行 prepareRuleSession，CoreServiceManager.runDirectCoreBlocking 又 Future.get 最多 10 秒。工作移到 executor 不消除调用线程等待。cancel(true) 不能证明 cgo 退出。成功写入前没有可见的启动代号复核。DirectCoreRulesRepository.recordActivationSuccess 先写激活，再读改写 editor 清 pending，存在跨进程并发覆盖窗口。用延迟 native、E1 启动期间保存 E2、撤销及超时注入验证。建议服务拥有单一串行生命周期和失效代号，提交前再校验所有权，迟到结果只能清理，编辑端只消费确认版本或用原子条件更新。禁止悬挂 fd、关闭后来者 fd 或清除 E2。

### P0.2 切网、规则代和链身份（R02、R05–R08）

- DirectCoreExperimentalBackend.kt:436 起 reload 先建 Kotlin 候选，再 prepareReload、stop、start。真正严格编译在旧实例停止后，文件可能在两阶段间变化。新 start 失败会清 activeSnapshot，CoreServiceManager.reloadIndependentCore 失败返回，stopIndependentCoreLoop 又依据 activeSnapshot 决定是否 recordStopped。存在 UI、MMKV、TUN 和 native 不一致风险。旧实例仍存活的“构造失败”与旧实例已停的“启动失败”应分开处理。后者撤销运行标记、保留最后成功内容并显式阻断或受控恢复，同一 fd 只允许一名所有者。每个失败点验状态和真实路由。
- G/cmd/dcengine/main.go 保存一次性 handover，reload finally 清理。fakeip.go:168–187 只比较 FakeIP 开关和 TTL，复用 pool 和 directHints。域名反查会重新选路，但 real_dns.go 的共享地址提示包含旧 matchDecision/order，preflight.go:310 可直接沿用。当前冻结快照同代切网合理。禁止把它直接推广到热换规则或跨会话缓存。加两域共享同 IP、旧 DIRECT 改 REJECT、同 TTL、故障后普通重新启动的测试。新代不继承旧判断，地址未知必须拒绝。FakeIP 关闭时切网也要测应用缓存真实 IP 而域名关联已丢失的结果。
- K/core/DirectCoreRules.kt:815–837 的链顶层用 GUID，成员由备注再查唯一节点，GUID 仅冻结在内存。改名、重复和同名替换应分别测，尤其“旧节点删除后另一节点独占相同备注”。建议保存稳定成员 ID 和订阅身份，歧义或身份漂移先拒绝再重绑。Android 当前限定双跳，Go 图上限八跳，不能按 Go 上限宣传 UI。G/route/mux.go 的 via 递归、outbound/client.go 与 shadowsocks.go 的传输保护必须用首跳中断、末跳中断、UDP 和 DNS 失败验证绝无缩链。历史真实 ISP 落地、指定规则和默认出口结果支持基本可用，不覆盖所有失败组合。

### P0.3 XUDP 间歇失败与大输入（R05、R08、R09）

- 门禁和优化文档均出现 JNI/TUN 第二轮 XUDP 等待回复超时，原命令复跑通过。按未解决处理，不能推断是服务端、超时过短或产品必现。先固定相同 HEV、JDK、Go、依赖和同一个二进制，保持原 deadline，循环双轮启动至少 100 组，再独立做冷进程组。记录轮次、启动代号、单调时钟、UDP 目标创建/复用、fd 交接、XUDP 写读、服务端接收及 TUN 回注，保留首个失败。对照纯 Go、本机回环、合成 TUN、无 MUX 与 Vision XUDP。要求 0 超时、0 错代、0 fd 持续增长，失败必须定位后补红灯用例。连过也只说明本次未复现。
- G/route/text.go:274、900 先 strings.Split 全部换行，再按 min(len(lines),maxRules) 预分配规则切片和去重表。字节受限不等于行向量受限。大量空行、注释、重复行或多集合能让有效条数很低而峰值很高。先用离线合成阶梯样本量化，不能拿手机做内存极限实验。建议流式遍历、物理行与总预算双限、分段预留，超限整批失败保留旧版。验证 BOM、CRLF、原行号、重复计数和 108260 条正常集无回退。

## 3. P1 · 先测再决定是否继续改

### 索引共享安全与内存（R01、R02、R04、R09）

G/route/conditions.go 的 ruleSink 在构建期间用完整 destination 作键，含 kind、outbound.Config 和 alias。internDestination 保存按值传入的 d 的地址，未见循环变量复用或运行期改写。orderedRule 单独保存 order、条件及 source，决策解引用取值。出口复用没有合并规则优先级。同一配置不同别名不应共用同一个 destination。构建完成后 exact/suffix、IPv4/6 索引只读，正则和关键词仍顺序扫描，端口范围等引用也必须保持只读。**本实例内共享合理，不代表整个 Engine 可跨实例复用。** 禁止将含凭据的 destination、指针、dialer、连接表、MUX、DNS、计数或协程写进缓存。

- 保留 memory_budget_test.go 的 3 万行 TotalAlloc ≤40 MiB 和末行命中测试，另测 GC 后存活、构建峰值和分配数。此测试只校验 DIRECT 与末行，不证明别名、链、条件、并发等价。加同节点双别名、同域多条件、不同来源重复、正则抢先、IPv6、并发 Explain/Serve/Close。用固定种子的简单有序参考匹配器与现实现逐条对照动作、别名、目标、来源和行号。原版对照要保留链功能，不能直接拿缺新功能的 HEAD 作唯一 oracle。
- appendLogical 同时存在域名和 CIDR 时跳过两端索引，并标记 native never。若仍允许导入组合 MATCH，明确此类规则语义，无法求交的拒绝规则不能静默变成 FINAL。增加用例或导入即拒绝。text 模式前 253 条 IP 进 NativePlan，其余在 Go。验证 252/253/254 交界、通用端口条件抢先、同网段交叠、DNS 53 与两个合成池。C 的 v2 reject 是交 Go。FakeIP 关闭或嗅探开启时 native 计划不下推用户 Direct，CPU 要单独分组。
- 现有 16.1 MiB 存活堆优先保护，不再为减少几 MiB 改写 trie 或强制 GC。先看 10–30 分钟回落、30 次重启后的低水位、峰值、PSS+swap、GC 和 fd。若持续增长，分别抓 Go inuse/alloc、Dalvik、native 和文件映射。Unknown 只作线索。

### 缓存取舍

现有保存去重、来源物化文件复用、每次启动一次编译是三个机制。R09 的跨进程复用仍未验收。先测 UI 与服务线程等待、两次 GeoSite 解析、端点 DNS 及 native 编译贡献。优先把阻塞准备移出服务主线程并串行提交，减少重复构造，最后一次实际文件摘要验证必须保留。若同代切网编译显著，仅先共享进程内不可变规则结构，以出口符号 ID 绑定每代重新核验的节点。先评估重复保留旧索引导致的双峰。

**建议决策阈值，非既有用户承诺。** 若代表性冷启动编译中位数同时超过 100 ms 和端到端 20%，或 p95 主要被编译拖慢，再试缓存。先证明命中使端到端 p95 改善至少 15% 且高于 AA 噪声，内存和失败路径不回退，否则不引入磁盘格式。无论是否实现，继续将持久缓存标为未验。

磁盘方案只保存无凭据、可重建的匹配数据。键覆盖格式及编译器版本、规范化规则顺序、条件、启停、别名绑定及链版本、所有集合内容摘要和解析选项，NativePlan 另含 MTU、FakeIP、嗅探设置。节点身份和网络解析每次重新验证，不能缓存旧端点当结果。并发只允许单写，完整性和边界检查后原子发布。损坏、过期或错版本从已验证输入重编，来源缺失或摘要不符必须拒绝，不能用缓存绕过。冷进程、同进程、进程被杀、断写、版本切换、仅改节点或一个文件均需验收。

### 实际产品路径与依赖（R03、R04、R07、R08、R10）

- 服务独立分支按 independentInterfacePlan(snapshot.mtu) 建双栈默认路由和专用 DNS，默认 bypassLan=false。当前 LAN 由规则决定，不能用历史旁路模式的成功证明当前 UDP、mDNS 和广播。R03 保留 WiFi Mic、局域网真实双向流和多应用。Wi-Fi 守护暂停、手动覆盖和离网恢复按最新产品决策保留。
- G/route/dns.go:434 明确直连返回真实地址，混合需保留身份的规则和代理可走 FakeIP。关闭时按策略用真实 DNS。preflight.go:271 起区分合成地址、真实 IP 关联与显式 IP 优先级。单测需覆盖 CNAME 最短 TTL、共享 CDN 歧义、前置条件拒绝、DNS 上游返回保留地址。真实 A/AAAA、实际 IPv6 连接和 QUIC 各自验收。不要为兼容家庭网关遗留合成地址而放宽未知地址拒绝。
- 同一 APK 实查 libdcengine.so 12599784 字节、libdirectcore.so 396056、libgojni.so 34880464、libhev-socks5-tunnel.so 362592 及三个旧 dat。未见 Root 独立可执行库。CoreServiceManager:59 已改 lazy，独立分支跳过旧 HEV 和 Root LAN。CoreTestService、SubscriptionUpdateService、RealPingWorkerService、About/CheckUpdate、CertificateFingerprintManager 仍有旧符号。**在包内不等于已加载。** 冷启动、打开版本页、订阅和测速后按进程核实映射及唤醒；不能按 APK 字节估 PSS。
- 先隔离残余调用和自动任务。新旧同功能、同规则的测量完成后另建独立包对照，明确 Gradle 输入、CI 仅构建所需 AAR，检查四 ABI、DEX、Manifest、动态依赖、资产与运行时映射。保留 patched HEV/lwIP 和成熟协议模块，不因含 sing-box 组件就重写。GeoSite 分类、独立更新、断网回滚、MMKV 外文件在干净设备恢复和 GeoIP 数据路径应先验收。保留原项目回退，禁止以体积收益冒充节电。

## 4. 可复现实验与放行条件

以下都是下一轮建议，未在本次执行。先记录同一源码快照含未跟踪文件的清单摘要、工具链、包 SHA、版本、ABI、开关、规则行数与公开数据摘要、网络类型、温度、进程列表。只记匿名实验 ID，不导出节点、密钥、地址、私有规则和原始请求。失败轮保存原因，不以上一次成功替代。

1. **主机微基准。** G 下先跑 `go test -race -count=1 -tags with_utls ./...` 和 `go vet -tags with_utls ./...`。单独非 race 跑 `go test -tags with_utls -run '^TestLargeGeoSiteCompilationMemoryBudget$' -count=10 ./route`。补 benchmark 固定空集、3 万合成、108260 行公开物化文件（2876870 字节，SHA-256 `25b67f21ea263a3e8cd6b809ce328c1729b5d02e07af90ecc65f9de912b87ff0`）、重复和注释密集样本。构造输入在计时外，分别 Preflight、New、两者连续和查询，固定 GOMAXPROCS、Go 版本，10 次以上独立进程。强制 GC 只用于独立剖析，用 KeepAlive 保住引擎，报告 TotalAlloc、HeapAlloc、Sys、Released、峰值及 p50/p95。零选路差异是前置门槛。
2. **启动。** 同一单调时钟记录点击、服务收到、快照/Geo/节点完成、TUN establish、节点解析、JNI 入参、Go 解析/散列/索引、C ready、版本确认、首个 DNS 成功及首个受控请求完成。分别报告点击到 ready 与首包，区分预先授权、冷进程、热启动、同代切网。每格至少 30 次，报告失败率、p50/p95、最大值和主线程阻塞。建议零错误代、零 ANR、零重复编译，p95 不劣于同条件基线 10% 以上。慢 DNS 与损坏源另测，不与正常值混算。
3. **公平对照。** 分三组做。旧 HEV+Xray 对新产品测真实体验；同一新内核仅切换索引实现测因果；同一新内核空规则与真实集测规则成本。固定构建优化、MTU、协议/flow、单跳、DNS、日志、诊断、相同出口与实际字节，无法对齐的条件单列。先重复历史 20 秒空闲和 12 MiB 限速样本作桥接，再用可控服务器及独立被 VPN 接管的客户端，确认未被 LAN 直连或应用自身排除。每项至少 3 个 ABBA 与 3 个 BAAB 区组并插入 AA。报告配对差及区间，区间跨零或未超过 AA 噪声标为无结论。
4. **数据面与内存。** 直连、加密单跳、两跳分别跑 300 MiB 固定 5 MiB/s 和不限速 ≥60 秒，单流、四流、短连接、上传下载和 UDP 小包分开。核对摘要、首末跳、TUN 字节、重传和失败。核数取实际 CLK_TCK，按 PID/starttime 分出 daemon、UI、其他进程和系统 CPU。CPU 秒/GiB = Δ(utime+stime) ÷ CLK_TCK ÷ 成功载荷 GiB。报告原始及同窗口空闲校正值、吞吐、p95、CPU/千连接、唤醒、丢包。PSS 在 5/25/60/300 秒、传输结束和结束后 60/300 秒取样，含 swap 单列，采样与 CPU 轮错开。建议相同构建负载下吞吐降幅或单位 CPU 增幅超过 10% 且超噪声才立专项。若全 App 回退先查 UI、诊断定时器及通知，若 daemon 回退再查 socketpair、TUN 包长、读写次数、分配和 MUX。
5. **真实耗电。** 设备授权后拔 USB，固定电量区间、温度、信号、网络和后台状态，熄屏，避免持续 ADB 采样。关闭 VPN 基线、旧版、新版分组；空闲 ≥60 分钟、固定速率等字节批量传输、固定间隔小请求分开，多轮轮换。记录电量计单位及分辨率、起止电荷、温度、网络变化和唤醒。报 mAh/h、mAh/GiB，电压有同步读数才积分能量。若读数不足 10 个量化步长则延长，先 AA 再配对，差异超噪声且方向稳定才谈整机收益。
6. **交付门禁。** 后续按根 AGENTS 的 regression-first 约定先红灯，再 `bash direct-core/checks/regression.sh`，阶段末用 `bash direct-core/checks/regression.sh --full`。逐项记录 FAIL、SKIP、NOT RUN。官方 Xray MUX fixture 是独立互通测试，早期通过不代表本轮执行，Vision 不得当普通 TCP MUX。最终同一 APK 与恢复后的快照再跑 R01–R10，重点是 DNS、Wi-Fi/蜂窝、真实 LAN UDP/IPv6、暂停手动覆盖、反复启停、备份恢复及错误出口零容忍。

## 5. 交给下一轮的优先级

| 优先级 | 先交付的证据 | 何时继续 |
|---|---|---|
| P0 | 真正 native 编译计数、故障注入与版本一致性、链成员替换防误投、XUDP 首失败定位、异常集合峰值 | 正常启动一次编译，错误配置和链零误投，失败无假成功，间歇异常有可复现证据 |
| P1 | 冷热启动剖面、高吞吐 CPU、长时 PSS、断电 ABBA、旧调用实际加载、恢复与 LAN 矩阵 | 数据超出噪声再选择优化点。旧依赖隔离可并行，不混入索引 A/B |
| P2 | 有条件的持久化编译缓存、第二轮索引压缩、数据面结构改造、旧包物理剥离 | 各自独立对照、可回退。若旧运行时在正常独立路径被唤起，阻断该调用立即升为 P0 |

**本次 Not run** 仅核读工作树、测试、文档及本地 APK，没有启动测试、构建、手机、模拟器、网关或真实节点。历史 373 项 JVM 与 host gate 复跑通过均为记录引用，未将已知 XUDP 超时抹去。完整电池、高吞吐、启动总时间、跨进程缓存和最终设备矩阵仍开放。
