# 独立内核第二阶段 · 域名分流与 VLESS 出站

基于 codex/direct-core 的 0634ee66。目标为可交给 VpnService 的独立 Android 库，完整验证从 TUN 到代理出站的链路。保留原有 direct-v1 模式和原客户端，暂不启用日常代理、不改 UI、不覆盖安装。禁止 adb、模拟器、真实节点或订阅，只允许本地回环测试和公开依赖下载。

## 使用方式

一次提交严格的 JSON。version=2。未知字段、重复键、无效参数、未知出口、空规则条件、冲突或不支持的设置报错，错误不能携带密钥或完整输入。出口名唯一，direct/reject 为保留名。至少一个代理，default 必须是已有代理名，允许显式 direct 和 reject 规则。server 使用字面 IP 避免代理启动时 DNS 循环。配置不复制 Xray 通用格式。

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
- Vision 模式明确拒绝 UDP 443，其他 UDP 依赖服务端支持 XUDP。节点地址需要预先解析为 IP，serverName 用于握手。示例地址和密钥仅供格式参考。
- 验收分层。主机回环核对协议及目标，交叉构建检查四个 ABI 和导出符号。实际 Xray 服务端互通、Android 上的 VPN 生命周期、移动网络切换及同机 CPU/耗电对比需要另行验证。接入及复现命令见 [模块说明](../direct-core/README.md)。

## 本次验收记录

macOS 主机完成带 with_utls 的全模块单测、竞态检测、go vet 和 go mod verify。原生 host tests、JNI 自身排除检查和 v1 双栈回归通过。TestTunnelToVision 在同一进程两次启停，测试用 TUN 经 HEV 输入 DNS TCP/UDP，两个本地临时 REALITY 服务端分别核对默认 TCP 和指定出口 XUDP 的域名、端口和回复，并验证 IP Direct 和 DNS 拒绝。服务端与客户端共用协议库，不能替代 Xray 服务端互通测试。

JDK 21、NDK 27.0.12077973、Android 36 编译平台，minSdk 24。direct-engine.aar 包含四种 ABI 各自的 libdirectcore.so、libdcengine.so 和公共 classes.jar。导出符号、Go 库 LOAD 对齐和压缩包完整性检查通过。产物为本地构建，不提交二进制。

本次 AAR SHA-256 为 `57c974e3b6aebb2e5a6234759a0304f59dba7f1d20d88a524943668b520b59cb`。
