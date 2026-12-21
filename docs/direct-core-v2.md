# 独立内核第二阶段 · 域名分流与 VLESS 出站

基于 codex/direct-core 的 0634ee66。目标为可交给 VpnService 的独立 Android 库，完整验证从 TUN 到代理出站的链路。保留原有 direct-v1 模式和原客户端，暂不启用日常代理、不改 UI、不覆盖安装。禁止 adb、模拟器、真实节点或订阅，只允许本地回环测试和公开依赖下载。

## 使用方式

一次提交严格的 JSON。version=2。未知字段、重复键、无效参数、未知出口、空规则条件、冲突或不支持的设置报错，错误不能携带密钥或完整输入。出口名唯一，direct/reject 为保留名。至少一个代理，default 必须是已有代理名，允许显式 direct 和 reject 规则。内核配置的 server 仍只接收字面 IP 以避免代理启动时 DNS 循环；App 适配层可为合法域名节点在启动或网络切换重载时，通过当前已授权非 VPN 网络 DNS 解析一次并把字面 IP 交给内核，保留原 serverName/SNI 与其他协议、认证、TLS 校验，不写死解析结果、不回退其他解析器、不改写安全策略。配置不复制 Xray 通用格式。

```json
{
  "version":2, "mtu":1500,
  "dns":{"upstream":"192.0.2.53:53","ttl":60},
  "outbounds":[{"name":"primary","server":"192.0.2.5","port":443,"uuid":"00000000-0000-4000-8000-000000000001","serverName":"www.example.org","publicKey":"AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA","shortId":"0123456789abcdef","fingerprint":"chrome","flow":"xtls-rprx-vision"}],
  "rules":[{"domain":"video.example.cn","outbound":"primary"},{"suffix":"example.cn","outbound":"direct"},{"cidr":"192.168.0.0/16","outbound":"direct"},{"domain":"deny.example","outbound":"reject"}],
  "default":"primary"
}
```

规则按顺序首条命中。上例中 video.example.cn 走 primary，其他 example.cn 子域直连。每条必须有且仅有 domain / suffix / cidr 一种。域名转小写，忽略尾点，后缀只匹配本身或点分边界。显式 IP 只按 CIDR 处理。FakeIP 反查恢复域名，规则按域名执行，不能被 IP 规则覆盖。代理目的域名由远端解析。Direct 域名只允许显式配置的上游 DNS，禁止回退系统 DNS/代理失败转直连。

## 组件合同

独立 Go module 路径 v2raynew/engine，目录 direct-core/engine，Go 1.27。只复用必要协议库，不启动完整 Xray 或 sing-box。所有接口支持并发，失败返回 error，不记录敏感数据。

1. outbound 包（engine/outbound）提供 Config 结构字段 Name, Server, UUID, ServerName, PublicKey, ShortID, Fingerprint, Flow 全是 string，Port int，JSON tag 严格如上。func (c Config) Validate() error。func Dial(ctx context.Context, cfg Config, network, target string) (net.Conn,error)，network 为 tcp 或 udp，target 用 net.JoinHostPort 构造，保留域名，UDP 每次 Read/Write 一条报文，单一目标。必须 VLESS TCP+REALITY+Vision 真实客户端，支持裸 flow="" 的 VLESS+REALITY，默认提供 chrome。严禁自行实现密码学、关闭身份校验或明文降级。UDP 复用成熟库 XUDP，若特定流组合不支持明确拒绝。握手限时，失败关闭 fd。用本地独立服务端和临时测试密钥验证握手、实际 TCP 双向数据、错误参数与认证失败、Vision 和 UDP 行为，禁止外网业务。记录依赖、build tags 和兼容性。
2. route 包（engine/route）独占 JSON、DNS、FakeIP、路由、按名选择出口。func New(input string) (*Engine,error)，func (e *Engine) NativePlan() string，func (e *Engine) Serve(ctx context.Context, network, target string, local net.Conn) error，local 是 AF_UNIX 流或已连接数据报，Serve 阻塞处理单连接，负责清理、上下行和取消、TCP 半关闭、UDP 空闲超时，支持客户端先发或服务端先发。func (e *Engine) Close()。代理使用 outbound.Dial。测试可注入 dialer 检查目标、无 DNS 泄漏，无隐式回退。
3. 域名 DNS 由 Go 在 TCP 与 UDP 53 截获处理，处理 DNS 报文及 TCP 长度，验证问题避免越界。A/AAAA 对允许的域名返回合成地址，reject 拒绝，HTTPS/SVCB 等类型不得泄漏代理域名或真实地址。Fake 池 198.18.0.0/15 和 fd00:198:18::/96，TTL 有界且容量受限，稳定双向映射，过期地址不能被误分配给其他域名，池耗尽失败关闭。未知合成地址一律拒绝。配置 DNS 上游仅用于已匹配 Direct 的域名，限定字面地址、超时、校验响应与类型。测试 DNS TCP/UDP、并发、双栈、异常、顺序、缓存、失效、多出口。
4. NativePlan 为兼容 direct-v1 的字符串，首行 direct-v1 <mtu> reject，先追加两条 any <fakeCIDR> reject，再按顺序为所有 IP 规则写 any <cidr> direct 或 reject（非 direct 统一编码 reject），LF 结尾，合计最多 256 条。在 v2 下 reject 表示交 Go 重新决策；只有实际明文 IP direct 留在原 C 快路径，53 强制交 Go。在 v1 下 reject 含义不变。
5. Android 桥接在 engine/cmd 和 native 完成。C 仅在建流时按原始目标交付 Unix socketpair 的一端给 Go，TCP 用流、UDP 每目标用数据报。控制通道私有，禁止开放监听端口。Go 在单独线程运行，不在 HEV 协程栈回调 Go。失败拒绝，停止取消连接回收 fd。Android 提供新启动入口，拒绝未排除自身的 TUN fd。原 v1 独立构建仍可用。

## 交付和证据

- 源码、锁定依赖、示例、构建脚本、接入说明。仅在当前个人分支提交，不发布私有配置。
- Go test、race、vet，原 C 回归、Go/C 与 JNI 集成、Android 四 ABI 构建检查。禁止编造设备或性能数据。
- 记录真实实现、限制和待验证项。当前只做 VLESS + REALITY + Vision 出站，其他协议、图形界面、规则订阅、链式代理等另行评估。

## 选型与实际边界

核对 Xray-core 88227214 的 app/dns/fakedns、app/dns 和 app/router。FakeDNS 有双向 LRU 映射，但地址淘汰和复用策略不满足本阶段的过期隔离要求。完整 DNS、路由组件依赖 Xray 运行时服务。保留协议库边界，用 sing-box/common/tls 建立 REALITY，用 sing-vmess/vless 处理 VLESS、Vision 和 XUDP。DNS 报文使用 x/net/dns/dnsmessage。精简配置、规则、缓存与 FakeIP 生命周期由本模块管理。依赖版本以 engine/go.mod 与 go.sum 为准。

| 输入 | 处理路径 |
| --- | --- |
| 普通 IP 且命中直连 | HEV 直接建立系统套接字 |
| TCP 或 UDP 53 | Go 应答，拒绝域名返回 REFUSED，允许域名的 A 和 AAAA 返回 FakeIP |
| FakeIP 直连域名 | Go 查询指定明文 DNS 上游并直连真实地址 |
| FakeIP 代理域名 | 只向所选 VLESS 服务端发送原域名作为目标 |
| 未命中规则 | 走默认代理，失败关闭该流 |
| 未知或失效的 FakeIP | 拒绝连接，即使存在覆盖全网的直连 CIDR |

- NativePlan 最多容纳 254 条用户 CIDR。每次启动最多 4096 个活跃映射，合计最多分配 131072 个槽位。过期回收内存，同一轮不复用地址。重启会随机选择起点，不持久化旧映射，不能保证跨重启无碰撞。
- 域名规则依赖客户端使用隧道内 DNS。应用自带 DoH、系统加密 DNS 或已有真实 IP 缓存可能只留下 IP，此时执行 IP 规则或默认代理。Direct 仍经过 TUN，域名 Direct 也经过 Go。代理路径省掉 SOCKS 握手，但每个流仍有本地 socketpair 和数据复制。
- Vision 模式明确拒绝 UDP 443，其他 UDP 依赖服务端支持 XUDP。内核出站仍只接收字面 IP；域名节点由 App 适配层在启动或网络切换重载时通过当前已授权非 VPN 网络的 DNS 解析，超时、取消、网络变化和失败均显式报错且不输出节点域名或地址，serverName 始终作为原 SNI 用于握手。示例地址和密钥仅供格式参考。
- 验收分层。主机回环核对协议及目标，交叉构建检查四个 ABI 和导出符号。实际 Xray 服务端互通、Android 上的 VPN 生命周期、移动网络切换及同机 CPU/耗电对比需要另行验证。接入及复现命令见 [模块说明](../direct-core/README.md)。

## 本次验收记录

macOS 主机完成带 with_utls 的全模块单测、竞态检测、go vet 和 go mod verify。原生 host tests、JNI 自身排除检查和 v1 双栈回归通过。TestTunnelToVision 在同一进程两次启停，测试用 TUN 经 HEV 输入 DNS TCP/UDP，两个本地临时 REALITY 服务端分别核对默认 TCP 和指定出口 XUDP 的域名、端口和回复，并验证 IP Direct 和 DNS 拒绝。服务端与客户端共用协议库，不能替代 Xray 服务端互通测试。

JDK 21、NDK 27.0.12077973、Android 36 编译平台，minSdk 24。direct-engine.aar 包含四种 ABI 各自的 libdirectcore.so、libdcengine.so 和公共 classes.jar。导出符号、Go 库 LOAD 对齐和压缩包完整性检查通过。产物为本地构建，不提交二进制。

本次 AAR SHA-256 为 `57c974e3b6aebb2e5a6234759a0304f59dba7f1d20d88a524943668b520b59cb`。

## 逐行规则与规则集刷新验收（2026-12-20）

后续增量保留旧 JSON 格式，同时提供 [逐行规则](../direct-core/engine/route/README.md) 和 [主动刷新规则集](../direct-core/README.md#规则集刷新)。本轮 macOS 验收：Go 全模块竞态测试和 vet 通过；`WITH_ENGINE=1 bash direct-core/checks/check.sh` 的模拟订阅、原生双栈、JNI 与本机回环集成测试通过。

独立 AAR 位于 `direct-core/native/build/verified-v2-rules/direct-engine.aar`。校验了压缩包完整性、四种 ABI 及 `RuleSubscriptions.class`。SHA-256：`6b3e32d247dfc0e2a8502f8821c1192c219b4838d23e4d203a671dab95dbc539`。此为本地构建，不纳入版本控制。

Not run：现有 App 接入、应用 APK 构建、Android 真机/模拟器、真实订阅和节点，均不在本轮独立库验收范围内。

## 域名节点启动解析验收（2026-12-20）

内核与旧 Xray 路径未改，Go 仍拒绝域名 server；App 适配层新增注入式端点解析器与严格 DNS 报文校验，并保留原字面 IP 直通路径。JVM 离线回归覆盖域名成功解析并保留协议/UUID/公钥/指纹/flow/SNI、IPv6 结果、同一构建内主机复用、字面 IPv4/IPv6 不调用解析器、无网络/无 DNS/超时/取消/网络变化/异常/非法域名/非法解析结果显式失败且错误与日志不泄漏节点信息，以及 DNS 事务 ID、问题、类型、压缩指针与边界校验。

本轮 App JVM 全量单测 305 项通过（其中 direct-core 相关 29 项，新增 12 项），`:app:compilePlaystoreDebugKotlin` 通过；离线构建 `-PDIRECT_CORE_TEST_BUILD=true -PABI_FILTERS=arm64-v8a` 的 Play Store Debug APK，包名 `com.v2ray.ang.directtest`，含 `libhev-socks5-tunnel.so`、`libgojni.so`、`libdirectcore.so`、`libdcengine.so`。Not run：真机/模拟器 VPN 生命周期、Android 实际网络 DNS 查询与网络切换、真实域名节点、认证/TLS 握手及流量。

## 端口/网络条件路由与 Native 交接验收（2026-12-20）

本轮保留旧 JSON 与逐行规则兼容，新增端口列表（单端口、闭区间、逗号组合、`0-65535`）与 `tcp`/`udp`/`tcp,udp` 条件。App 映射器不再拒绝端口/网络条件，而是把单个 `RulesetItem` 内的域名/CIDR 列表（OR）、端口列表（OR）、网络（AND）组合成一条 `MATCH` AND 规则；无额外条件的旧规则仍输出原逐行格式。Go v2 JSON `rules`、逐行标准规则修饰符和 `MATCH` 规则均按顺序首条命中；端口/网络通用规则同时作用于域名与 IP。NativePlan 对带条件的 IP 规则以及排在任何端口/网络通用规则之后的 IP `direct` 统一编码为 `reject` 交回 Go，避免 C 快路径绕过端口条件或破坏首匹配；更早的无条件 IP `direct` 仍保留快路径。

验证结果：

- `(cd direct-core/engine && go test -race -tags with_utls -count=1 ./... && go vet -tags with_utls ./...)` 通过。
- `HEV_SRC=<fixed 74a76b9e checkout> bash direct-core/native/scripts/run-host-tests.sh`：C 配置/运行时/隧道与 Java 策略测试通过。
- `WITH_ENGINE=1 bash direct-core/checks/check.sh`：Python Go→C 策略契约、真实 HEV 双栈回环、JNI 自排除，以及 `TestTunnelToVision`（含新增端口/网络通用规则先于 catch-all CIDR 的 native→Go 交回拒绝流）通过。测试只使用本地回环合成配置，未访问真实节点、订阅或外部网络。
- Android JVM 离线单测（`:app:testPlaystoreDebugUnitTest`）在 `DIRECT_CORE_TEST_BUILD=true` 与 `false` 下均通过 306 项、0 失败；新增合成用例覆盖端口/网络合法与非法边界、AND/OR 组合、IPv4/IPv6、TCP/UDP、旧规则输出不变、无 `MATCH` 拆分与显式拒绝 protocol/process。
- 离线重建 `direct-engine.aar`（`WITH_ENGINE=1 bash direct-core/package-android.sh`）包含四 ABI 的 `libdirectcore.so`、`libdcengine.so` 与公共 Java 类，SHA-256：`6299625536f7d8096a8a223476dbc1775f951bff0a27b9d3a7e1d60ba244147e`。已放到 `V2rayNG/app/libs/direct-engine.aar`，保留原 `libv2ray.aar` 与 `V2rayNG/app/libs/arm64-v8a/libhev-socks5-tunnel.so`。
- 离线构建独立测试 APK：

```sh
./gradlew --offline -PNDK_VERSION=27.0.12077973 \
  -PDIRECT_CORE_TEST_BUILD=true -PABI_FILTERS=arm64-v8a :app:assemblePlaystoreDebug
```

产物：`V2rayNG/app/build/outputs/apk/playstore/debug/v2rayNG_2.4.7-directtest_arm64-v8a.apk`，包名 `com.v2ray.ang.directtest`，APK 内 `lib/arm64-v8a/` 含 `libhev-socks5-tunnel.so`、`libgojni.so`、`libdirectcore.so`、`libdcengine.so` 四个目标库（另有应用依赖库）。

已知差距与边界：

- `protocol`（需要 TLS/HTTP/BitTorrent 等嗅探）与 `process`（需要 Android UID/包名）无法在现有 TUN→HEV→Go 路由路径等价实现，继续显式拒绝，不静默忽略或降级直连。
- 同一 `RulesetItem` 同时含域名和 IP 时按 Xray AND 保留为单条规则；当前目标只有域名或字面 IP 一种形态且不做嗅探/额外解析，因此该规则不会命中，也不会被拆成 OR。需要域名与 IP 同时匹配的配置需另行支持 domainStrategy/解析/嗅探，本轮不猜测用户配置。
- `port`/`network` 条件不改变 DNS 53 端口由 Go 本地拦截的既有路径；仅端口/网络 reject 规则不会因域名 DNS 查询而把整域标记为 reject。
- 未运行真机/模拟器、VPN 生命周期、真实节点/认证或外部网络；未验证 C 快路径在这些条件下被有意关闭后的性能影响。

## UDP443/TCP 回退排查与隐私聚合诊断（2026-12-20）

本轮只增加诊断与可观察性，未改协议、加密、安全校验、拒绝语义或路由选择，也未改变旧 Xray 路径和独立空白规则模式的规则行为。未运行 adb、真机或外网节点。

已核对的实际边界：

- Chrome 发起 QUIC（UDP/443）时，HEV 把该流交给 Go；Go 按默认/所选代理匹配后调用 `outbound.Dial`，Vision 在建立任何到节点连接之前返回 `vision_udp443` 拒绝。HEV 收不到该流的任何 UDP 响应，不会生成 QUIC 内容，也不会静默改走直连。
- Chrome 的 TCP/HTTP2 回退走同一条 TUN→HEV→Go 代理路径，但 network 为 `tcp`，不触发 `vision_udp443` 限制。本机合成测试中，同一域的 UDP/443 被拒绝且不到达本地 VLESS 服务端，TCP/443 仍通过 Vision 到达服务端并回显。
- 原先 `bridge.session.serve` 丢弃 `engine.Serve` 的错误和 panic；native 的 `tcp_connect_fail` 只覆盖直连建立失败，Go 侧代理拨号/拒绝分类不可见；v2 下 `udp_reject` 也看不到 Go 的 UDP/443 拒绝。因此仅凭旧日志无法证明浏览器实际走了代理 TCP 还是被本地拒绝。
- `ERR_QUIC_PROTOCOL_ERROR` 本身属于 Chrome 客户端/HTTP3 状态；内核合成测试只能证明“UDP/443 未送达代理且无响应、TCP/443 代理可用”，不能在缺少真机日志时断言浏览器错误码的唯一根因。没有把“必须支持 QUIC”作为修复前提。

新增诊断：

- 仅 `com.v2ray.ang.directtest` 独立调试包的测试入口可显式开关“隐私聚合诊断日志”，默认关闭；正常包和正常模式不会启用或输出。native/Go 诊断 API 同样默认关闭。
- 日志标签 `DirectCoreDiag`，只输出固定 `key=decimal` 聚合计数：TUN 入/出包数与字节、native 直连/拒绝/中继打开/中继结束/丢弃、Go 路由决定、代理 TCP 成功（拨号/转发）/错误分类（config/target/vision443/unsupported/network/tls/vless/timeout/cancelled/other）、代理 UDP 拨号与 Vision UDP/443 拒绝、DNS 查询路径及结果（FakeIP/拒绝/空/格式错误/SERVFAIL/上游查询与缓存命中）、bridge Serve 错误/panic。
- 不记录目的地址、域名、节点名、凭证、SNI、UUID、密钥或载荷内容。Kotlin 侧还会按固定 token 规则二次校验，异常内容整体丢弃。
- 补充了 native 中继打开/失败计数，以及中继目标收到非 EAGAIN 读错误时的 `udp_relay_eof` 分类；未改变空 UDP 报文处理和现有拒绝/超时语义，也未把该边界当作 `ERR_QUIC_PROTOCOL_ERROR` 的根因。

本轮离线验证：

- `(cd direct-core/engine && go test -tags with_utls -race -count=1 ./... && go vet -tags with_utls ./...)` 通过；不带 `with_utls` 的 `go test ./...` 也通过。
- `HEV_SRC=<fixed 74a76b9e checkout> bash direct-core/native/scripts/run-host-tests.sh` 通过（含 native 诊断默认关闭/开启输出检查）。
- `WITH_ENGINE=1 bash direct-core/checks/check.sh` 通过；`v2flows.py` 新增同域 UDP/443 拒绝（含重复探测仍无回复）、TCP/443 回退成功、代理目标未收到 UDP/443，并逐轮校验隐私 token 和聚合计数（含 `proxy_udp_vision443_reject`、`proxy_tcp_dial_ok`、`dns_fake_answer`、`tun_in_packets`）。
- App JVM 离线单测在 `DIRECT_CORE_TEST_BUILD=false/true` 下均通过（各 316 项、0 失败）；新增诊断开关门控、快照 token 清洗拒绝地址/域名/节点、控制器启停清空诊断状态等合成用例。
- 重建 `direct-engine.aar` 四 ABI 均导出 `DCEStart`、`DCEStop`、`DCEGetDiagnostics`、`DCESetDiagnosticsEnabled`，`libdirectcore.so` 含 `setDiagnosticsEnabled`/`getDiagnostics` JNI 方法，AAR 压缩完整性检查通过。SHA-256：`55a3c3149c8a37b0faea841b7e4a34803e9d35686199909541977500c214508a`（本地构建，不纳入版本控制）。
- 离线构建 arm64 APK 包名 `com.v2ray.ang.directtest`，内含 `arm64-v8a` 的 `libhev-socks5-tunnel.so`、`libgojni.so`、`libdirectcore.so`、`libdcengine.so`。产物：`V2rayNG/app/build/outputs/apk/playstore/debug/v2rayNG_2.4.7-directtest_arm64-v8a.apk`，SHA-256：`c4541c291b6205b4bd3e143b09648ce1da1906d5c8566793857b8a4ae6bb1e29`。Not run：真机/模拟器 VPN 生命周期、Chrome 真机 QUIC 日志、真实节点/订阅/外网、DNS 加密或网络切换。
- 用户报告的真机连通验证：用户本人最新确认，脱离家中 Wi-Fi 后独立测试包实际连接可行。本条仅记录用户报告的真机连通结果，不视为全量真机/模拟器 VPN 生命周期、Chrome QUIC 日志、网络切换或性能验收通过。

真机下一步验证方法（本轮未执行）：在独立测试包安装后，进入“内核测试”打开“隐私聚合诊断日志”，选择节点并确认使用独立空白规则模式，返回主界面手动开启 VPN；用 `adb logcat -s DirectCoreDiag`（仅记录上述聚合 token）观察。加载 `example.com`/`example.org` 时应看到 `tun_in_packets`、`proxy_tcp_dial_ok` 和 `dns_fake_answer` 增长；加载 Google HTTP/2 页面时 `proxy_tcp_dial_ok`/`proxy_tcp_relay_ok` 应增长。若 Chrome 触发 QUIC 且出现 `proxy_udp_vision443_reject`/`proxy_udp_err_vision443` 增长而 `proxy_tcp_dial_ok` 随后增长，说明 QUIC 被显式拒绝后 TCP 回退成功；若浏览器报错时该拒绝计数不增长，则需继续查客户端是否使用 DoH/缓存 IP 或真实节点握手失败，并依据 `proxy_tcp_err_*` 或 `dns_*` 分类定位。正常模式不开启该测试开关时不应出现 `DirectCoreDiag` 日志。
