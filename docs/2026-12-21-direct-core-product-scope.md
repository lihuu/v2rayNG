# 新内核设置与功能边界（2026-12-21）

用户指出：旧 UI 留有 FakeIP 旧开关、模式、Xray 最终配置、分应用代理、大量旧核心参数，预置页样式与原设计不一致。旧版功能显示不代表新内核支持。当前独立包完成了基础代理/规则/LAN 路径的部分真机验证，不是完整日用产品；原 App 与旧分支继续可用。以下先做功能/入口核对，未对正在运行的手机做任何修改。

## 1. 当前已有、应保留的产品能力
- VPN 连接、节点选择（目前已证 VLESS + REALITY + Vision；其他协议必须逐一验证，不支持的节点明确禁用）。
- 按规则第一命中，默认代理；DIRECT、REJECT、手动出口绑定；原中国白名单、全局预置；原预置的 OS LAN 绕过，FakeIP 与 VPN DNS 仍捕获。仅字面 LAN IP 已确认路径，局域网域名/mDNS 等须单独验收。
- GeoSite 来源 Loyalsoldier、原包内置基线、手动更新/版本/回滚；GeoIP 当前只使用内置 CN/private，下载更新未完成。数据入口统一，不展示旧资源下载与新数据并行的两个入口。
- 移动端原有主题、语言、节点列表外观和现有连接首页。保持用户满意的 Emerald 设计语言，规则编辑/预览置于高级层，默认只有预置模式和当前状态。
- MTU（独立快照有效；旧全局设置不能冒充当前活动 MTU），局域网绕过（原预置默认有效；自定义规则满捕获），固定双栈/FakeIP DNS，日志（只展示实际新内核日志/诊断）。
- 节点 URI、普通节点订阅、备份与恢复：保留必要基础能力，但检查独立快照及 GeoData 恢复和订阅是否借旧 HTTP 代理，未验收不得承诺。

## 2. 立即隐藏/移除的新内核旧入口（不是删除用户数据）
- MainScreen 设置：最终 Xray 配置、分应用代理、旧规则订阅及旧域名预览、旧 Geo 资源页面、Wi-Fi 自动暂停、旧依赖版本/检查更新。新规则编辑器自己的预检、数据更新和 Go 命中预览作为唯一入口。普通旧包不受影响。
- SettingsActivity / TV 等旧配置项：代理/VPN模式选择、Root/TProxy、LAN分享、附加 HTTP、本机 SOCKS 代理/账号/端口/共享、旧 HEV 选择及其日志/超时、旧 VPN 地址配置、IPv6旧开关及优先级、旧 DNS 设置/本地DNS开关/FakeDNS旧开关、sniffing/route-only、Mux/XUDP并发及策略、分片/Hysteria 跳端口、observatory测速组/负载均衡、旧测速URL/并发/IP信息、自动剔除与排序。新内核没有实现这些旧配置的实际行为。
- 旧节点组自动故障转移、多跳链、完整 Xray JSON/自定义 outbound、旧协议编辑/导入和证书探测入口：隐藏或显式标记不可用；不要把不支持的节点当作失败并删除。
- 旧 UI 条目有时不只是无效：例如分应用和附加HTTP 开启会使独立内核拒绝启动。应清理专版的读入边界、提醒遗留开关，不默默切入旧 runtime。

## 3. 明确需要独立设计/实现，不能伪装成已有
- FakeIP 目前是核心中的固定行为；PREF_FAKE_DNS_ENABLED 仅旧 UI，未接入独立引擎。若需要实际 OFF，定义真实 DNS 返回、域名身份恢复、共享IP冲突、DoH缓存、直连与代理域名解析、切换及故障安全。不能仅复用旧开关或简单关闭合成地址而丢失域名分流。暂展示固定行为，不提供无效开关。
- 分应用代理目前被独立路径拒绝；用户说不需要，产品范围先排除。Android VpnService 本身有允许/排除列表，但独立内核尚无对应验收。
- VPN 启动性能：现有 save/preflight、service prepare/preflight 与 Go New 重复编译；先量化各阶段、移走主线程重工作、避免重复解析同时保留失效关闭。
- GeoIP 正式同源更新、远程规则订阅、独立测速/实际出口验证、现有配置原子迁移与恢复、真机切网和后台、性能/功耗仍未完成。不能将旧功能“看起来可点”算作完成。

## 4. 后续原则
先冻结最小可用产品范围，按原需求逐项验收；再实现独立包的 UI 能力白名单（普通旧包和独立包隔离），保留已验证原版视觉布局，不另造调试页面充当产品 UI。先隐藏假入口，不急于物理删除旧代码；之后按架构评审 P0-D 明确剥离范围、备份与回退、安全验证，再移除旧核心依赖。开发版仍用独立包名避免覆盖用户稳定版；产品文案不以“测试版”掩盖真实能力，但不得提前宣称完整替换。用户当前工作连接保持不变。

## 5. 00:37 用户确认的新产品范围（覆盖前述候选）
- 不做分应用代理、Root、独立 HTTP/SOCKS 模式和代理共享、旧 TUN 切换；专用 VPN 即唯一运行模式。
- 明确要实现并真实验收：嗅探（HTTP Host/TLS SNI，QUIC 与加密/ECH另明确边界）、分片、Mux、FakeIP 可关闭；不可只接旧 UI 开关。预制分流和原默认配置继续保留、完整验证。
- 保留用户自行添加的 Wi-Fi 自动暂停、备份恢复；复核独立路径和独立快照以后再确认功能完整，不能直接移除。
- 分流页面严格复用 DESIGN.md / Emerald design token 及旧成品交互样式；先预置/当前生效状态，细节通过独立入口，技术字段等宽，统一组件配色/间距/形状、避免调试状态与长原始文本占满页面。
- 优先完成最小日用路径及启动时延，四项核心功能各自实现、用针对性的语义和真机验证验收，不在实现之前展示可点击旧开关。

### 00:44 implementation checkpoint

- Existing design tokens applied, old per-app / Xray advanced settings hidden; original Wi-Fi pause and backup screens retained.
- Core JSON, persisted snapshots, draft/preflight/activation and Compose settings now support Fake IP (default true), TCP HTTP/TLS sniffing (default false), TLS ClientHello bounded split writes (default false), and remote literal DNS (default 1.1.1.1:53). Source code and tests compiled; no implicit protocol downgrade.
- Fake IP off: A/AAAA via selected policy, proxied TCP DNS never silently falls back to direct, cache tracks only unambiguous associations. IP rule/domain rule first-match ordering; stale synthetic addresses rejected. Sniffing preserves original destination IP and replays bytes. TLS handshake split writes do not imply wire packet segmentation.
- Native IP direct fast path is disabled for real DNS or sniffing modes so full routing is evaluated. Performance/phone behavior still require measurement; this is not a performance claim.
- Go route / outbound tagged tests including race passed. Android DirectCoreRulesTest: 24 tests, zero failures. ARM64 AAR 7s, total build 30s, USB install success 00:44:31. APK SHA256 0af473123700a336dad500ef5241bff2d305708a020053f08b8e993cfbc7e489.
- Mux.cool: independent TCP multiplexing is not XUDP, and ordinary Vision flow cannot be silently repurposed. Non-Vision VLESS implementation and real loopback Xray interoperability pending; downloaded official server only as an isolated test fixture, not a dependency.
- Backup currently preserves MMKV snapshots, but immutable GeoSite cache files are outside MMKV; clean-device restore of pinned GeoSite materializations is not proven and needs an explicit acceptance case. Wi-Fi guard retains the original service control path.

### 00:48 implementation checkpoint

- Added Mux.cool carrier/pool and tests without importing Xray Go runtime. 8 concurrent streams / two destinations / one carrier verified against official isolated Xray v26.11.9 fixture (bare VLESS), race repeated eight times. REALITY layer + pool + fragmentation local loopback separately verified, plus plain/Vision fragmentation and original baseline. Vision explicitly skips ordinary TCP MUX; UDP remains XUDP.
- Engine owns pools per outbound config; stop closes pools and cancels dials. Mux pool cap 16 carriers, 8 streams per carrier, default disabled.
- Settings now include all four options, persist with snapshot; tests confirm identical preflight/activation JSON. New test app installed 00:48:44, 28s build, SHA256 84d37aba3f83e62f8daac95c9e49103a8f0060c24a12942fb243cac40ab0ff9c. Full tagged Go race tests passed with official Xray fixture.

### 01:03 real-device validation checkpoint

- Phone package installed 00:48:44: default mode verified on real cellular data (Wi-Fi disabled over USB; Google dynamic search succeeded; 16 proxy TCP successful, 0 proxy dial errors). All four switches visually read. UI test originally exited before confirmed pending snapshot; those runs are not accepted as testing new options.
- Confirmed pending v5 then reopened screen and read persisted Fake IP off / sniff+fragment+mux on; activation JSON read locally confirmed v5, and actual diagnostic counted zero Fake IP answers / zero DNS SERVFAIL. Google returned ERR_CONNECTION_CLOSED. Selected node is Vision; ordinary TCP MUX is gated off for that node. Default values restored and Wi-Fi verified on.
- Independent core settings section with short save action installed 00:59:24, 19s cached ARM64 build; Android 25+5 tests pass. Confirmed v9 activation, Fake IP off ONLY; same Google error with zero FakeIP and SERVFAIL, excluding sniff/fragment/MUX from this particular failure. Original settings restored to pending v10 and Wi-Fi back on. Local Vision IPv4/IPv6 literal target echo tests passed, so remote IP path failure is not established to be an encoding defect.
- Implemented deliberate hostname preservation for real-DNS associations when domain route wins or both use FINAL and selected destination is proxy. Real IP remains visible to client; DIRECT/explicit IP route preserves literal target; ambiguous cache has no hostname override, sniffing remains route-only and disagreement falls back to actual IP. Tagged Go race full regression passed. Rebuilding and verifying this change on phone; do not say fixed before successful live test.

### 01:05 live network acceptance

- Latest ARM64 installed 01:03:17, 25s build, SHA256 0f52648b39071104f73d6613b500f4bfcd4d121f1e294a9aa961112fa9716756. Android 25 rule/snapshot + 5 Wi-Fi guard tests passed. Full tagged Go route/outbound race tests passed, including integrated sniff byte replay and real-DNS domain/explicit IP precedence.
- USB cellular-only, confirmed MMKV pending v11 (Fake IP off, other features off): Google Italy dynamic query returned results, no browser error. Counters: 60 DNS UDP queries, zero synthetic answers, zero SERVFAIL, 17 proxy TCP dials OK, zero dial errors at observed sample.
- Confirmed MMKV pending v12 (Fake IP off, sniff and fragment on, TCP MUX off; current node is Vision): Google Spain dynamic query returned results, no browser error. Counters: 104 DNS UDP queries, zero synthetic answers, zero SERVFAIL, 40 proxy TCP dials OK, zero dial errors at observed sample.
- Corrected semantic: real DNS client sees real A/AAAA; unique DNS hostname may be preserved for a domain-selected proxy or FINAL proxy. Explicit matched IP route and direct dial remain numeric. Sniff only selects route, does not override target. The user node is Vision; TCP Mux.cool was verified against independent local Xray and REALITY test endpoints, not enabled on this incompatible node.
- Test durations include fixed automation waits, not speed benchmarks. No claims of CPU/battery improvement. Backup UI and MMKV persistence are retained; full clean-device restoration of external GeoSite materializations remains a separate gap.
