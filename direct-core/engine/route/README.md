# route · direct-core v2 路由器

`v2raynew/engine/route` 负责 direct-core 第二阶段的严格 JSON 配置、域名/CIDR 规则、FakeIP DNS 拦截、Direct 域名解析、按名称选择出口以及单连接的 TCP/UDP 转发。代理出站统一调用 `v2raynew/engine/outbound`。

## 公开接口

```go
func New(input string) (*Engine, error)
func NewWithDialer(input string, d DialFunc) (*Engine, error)
func (e *Engine) SetDialer(d DialFunc)
func (e *Engine) NativePlan() string
func (e *Engine) Serve(ctx context.Context, network, target string, local net.Conn) error
func (e *Engine) Close()
```

`DialFunc` 与 `outbound.Dial` 同签名；测试可注入 dialer 检查网络、目标和出口名，不访问真实节点。`Serve` 的 `network` 只能是 `tcp` 或 `udp`；TCP 的 `local` 为流式连接（AF_UNIX 流），UDP 的 `local` 为已连接数据报。`Serve` 阻塞处理一个连接，返回前关闭 `local` 以及已建立的远端连接。

## 严格配置

只接受 `version=2` 的 JSON，未知字段、重复键、错误类型、空条件、冲突条件、未知出口、非规范 CIDR、非字面 IP 上游、无效 TTL/MTU 均报错；错误不包含原始输入、UUID、公钥或其他敏感值。

```json
{
  "version": 2,
  "mtu": 1500,
  "dns": {"upstream": "192.0.2.53:53", "ttl": 60},
  "outbounds": [{
    "name": "primary",
    "server": "192.0.2.5",
    "port": 443,
    "uuid": "00000000-0000-4000-8000-000000000001",
    "serverName": "www.example.org",
    "publicKey": "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA",
    "shortId": "0123456789abcdef",
    "fingerprint": "chrome",
    "flow": "xtls-rprx-vision"
  }],
  "rules": [
    {"domain": "video.example.cn", "outbound": "primary"},
    {"suffix": "example.cn", "outbound": "direct"},
    {"cidr": "192.168.0.0/16", "outbound": "direct"},
    {"domain": "deny.example", "outbound": "reject"}
  ],
  "default": "primary"
}
```

- `mtu` 范围 `1280..9000`。
- `dns.upstream` 必须是带端口的字面 IPv4/IPv6（如 `192.0.2.53:53` 或 `[2001:db8::53]:53`），不允许域名；`dns.ttl` 范围 `1..86400`。
- `outbounds` 至少一个代理；名称唯一，`direct`/`reject` 为保留名；每个出口经 `outbound.Config.Validate()` 校验。`default` 必须是已有代理名。
- 每条规则有且仅有 `domain`、`suffix`、`cidr` 中的一种，并必须指定存在（或 `direct`/`reject`）的出口。
- 域名转小写、忽略尾点，后缀只匹配自身或点分边界；域名规则中禁止写 IP 字面量。显式 IP 只按 CIDR 匹配。
- 规则按顺序首条命中；域名目标和 IP 目标分别在其对应类型规则中保持原顺序。未命中走 `default`。

## 路由与 DNS 行为

- 发往 TCP/UDP 53 的连接由 Go 本地处理 DNS 报文（TCP 带 2 字节长度前缀，支持同一连接多查询）。报文与长度均校验，畸形请求返回 FORMERR/拒绝，不越界。
- 对未匹配 `reject` 的域名，`A` 返回 `198.18.0.0/15` 合成地址，`AAAA` 返回 `fd00:198:18::/96` 合成地址；同一域名的双栈共享同一槽位，稳定双向映射。TTL 有界，容量受限，过期槽位不会被重新分配给其他域名；池或容量耗尽返回 SERVFAIL/拒绝。分配起点随机化，避免重启后立即复用旧地址。
- `reject` 域名的 DNS 查询返回 REFUSED。HTTPS/SVCB 及其他类型不转发上游，也不返回代理域名或真实地址（空 NOERROR 响应）。
- 连接目标是合成地址时，先反查域名，再只按域名规则路由，**不会被覆盖该段的 IP/CIDR 规则改写**。未知、过期或池外的合成地址一律拒绝。
- 代理出口保留目标域名交给远端解析，不发起本地 DNS 查询；代理失败不回退直连。
- 仅匹配 `direct` 的域名使用配置的 DNS 上游解析（UDP，截断时回退 TCP，验证响应 ID、问题、类型与记录归属，支持 CNAME 链与有界缓存）。解析失败即拒绝，绝不回退系统 DNS。
- `direct` 明文 IP 直接连接；`reject` 在拨号前失败。

## NativePlan

兼容 direct-v1 的 ASCII 字符串，LF 结尾：

```text
direct-v1 <mtu> reject
any 198.18.0.0/15 reject
any fd00:198:18::/96 reject
<any> <cidr> direct|reject   # 按原顺序，仅 IP 规则；非 direct 统一写 reject
```

总数不超过 256 行（因此最多 253 条 IP 规则）。v2 下 `reject` 表示交给 Go 重新决策，只有真正的明文 IP `direct` 留在原 C 快路径，53 端口由 Go 截获。

## 转发语义

- TCP：双向同时转发，支持客户端先发或服务端先发；一端 EOF 时对支持 `CloseWrite` 的连接传播半关闭；取消或任一方向错误时关闭两端并回收 fd。
- UDP：保持数据报边界，支持双向首包、多出口选择及空闲超时回收（默认 60 秒，包内变量 `udpIdleTimeout` 可在同包测试中调整）。
- `ctx` 取消或 `Close()` 会关闭所有活动连接并取消在途拨号；`Close()` 可重复调用，之后 `Serve` 返回错误。
- 所有方法并发安全，不记录敏感数据。

## 测试与验证

本包依赖 `golang.org/x/net/dns/dnsmessage`。在完整模块中执行：

```sh
cd direct-core/engine
go test -race ./route
go vet ./route
```

测试使用本地回环 DNS/代理 stub 与可注入 dialer，覆盖严格 JSON、规则顺序与边界、NativePlan、DNS UDP/TCP、并发、双栈、异常报文、缓存与失效、FakeIP 过期/容量、无系统 DNS 回退、无代理侧 DNS 泄漏、多出口、上下行取消、TCP 半关闭、UDP 空闲回收等。测试不访问外网或真实节点。

## 限制

本包只负责路由与转发编排；VLESS TCP+REALITY+Vision 及 UDP 握手/传输由 `engine/outbound` 实现，Android JNI/C 桥接在 `engine/cmd` 与 `native` 完成。不包含规则订阅、其他协议、链式出口或图形界面。
