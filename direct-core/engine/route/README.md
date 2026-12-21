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
    {"domain": "video.example.cn", "port": "443", "network": "tcp,udp", "outbound": "primary"},
    {"suffix": "example.cn", "outbound": "direct"},
    {"cidr": "192.168.0.0/16", "port": "80,443,8000-9000", "outbound": "direct"},
    {"port": "443", "network": "udp", "outbound": "reject"}
  ],
  "default": "primary"
}
```

- `mtu` 范围 `1280..9000`。
- `dns.upstream` 必须是带端口的字面 IPv4/IPv6（如 `192.0.2.53:53` 或 `[2001:db8::53]:53`），不允许域名；`dns.ttl` 范围 `1..86400`。
- `outbounds` 至少一个代理；名称唯一，`direct`/`reject` 为保留名；每个出口经 `outbound.Config.Validate()` 校验。`default` 必须是已有代理名。
- 每条规则至少有一个条件，可选 `domain`、`suffix`、`cidr`、`port`、`network`，并必须指定存在（或 `direct`/`reject`）的出口。`domain` 与 `suffix` 不能同时出现；`port` 和 `network` 可单独组成仅端口/协议规则，也可与域名或 CIDR 组合。
- 同一规则内不同条件组之间是 AND：例如域名/CIDR 匹配 **且** 端口匹配 **且** 网络匹配；同一组内的多个值（如端口列表、多域名、多 CIDR）是 OR。多条规则仍按顺序首条命中，未命中走 `default`。
- 域名转小写、忽略尾点，后缀只匹配自身或点分边界；域名规则中禁止写 IP 字面量。显式 IP 只按 CIDR 匹配，IPv4/IPv6 均支持。
- `port` 使用 Xray 兼容列表：单端口、`a-b` 闭区间、逗号组合（如 `53,443,8000-9000`），范围 `0..65535`；`0-65535` 可作全部目标端口条件，实际连接端口仍为 `1..65535`。`network` 仅接受 `tcp`、`udp` 或 `tcp,udp`（大小写和逗号旁空格可忽略），其他网络显式报错。
- 域名与 CIDR 同时出现在一条规则时按 AND 解释；由于当前目标只有域名或字面 IP 一种形态，且不做嗅探/额外解析，该规则不会命中，也不会被拆成 OR 或改变默认路径。`protocol`（嗅探协议如 TLS/HTTP/BitTorrent）、应用进程/UID 条件仍不支持并显式拒绝；不实现 `domainStrategy` 的额外解析。

## 逐行规则（v2）

配置外层仍是 v2 JSON；保留 `version`、`mtu`、`dns`、`outbounds`，但用一个多行字符串字段 `ruleText` 代替 `rules` 和 `default`。两种写法不能混用。下面是解码后的字符串，写入 JSON 时用序列化器处理换行。

```ini
[Rule]
DOMAIN,docs.example.org,primary
HOST-SUFFIX,example.org,DIRECT
RULE-SET,blocklist,REJECT
IP-CIDR,192.0.2.0/24,DIRECT,no-resolve
FINAL,primary
```

- 从上到下首条命中。末尾必须有且仅有一条 `FINAL`，指向已配置的代理出口或它的别名。可以省略节标题，也可以用 Quantumult X 的 `[filter_local]`。兼容 BOM、CRLF 和整行 `#`、`;`、`//` 注释。
- 支持 `DOMAIN`、`DOMAIN-SUFFIX`、`DOMAIN-KEYWORD`、`DOMAIN-REGEX` 及对应的 `HOST` 别名；IPv6 用 `IP-CIDR6` 或 `IP6-CIDR`。CIDR 只匹配已有 IP；`no-resolve` 不触发额外 DNS。
- 标准规则行可在策略后追加 `port=...`、`network=...` 条件（AND），例如 `DOMAIN-SUFFIX,example.org,primary,port=443,8443-8444,network=tcp`、`IP-CIDR,10.0.0.0/8,DIRECT,no-resolve,port=443`。
- 需要把多域名/多 CIDR 与端口/网络组合为同一条 AND 规则时，使用 `MATCH,<条件JSON>,<策略>`；条件对象可含 `domains`（`full:`/`domain:`/`keyword:`/`regexp:` 数组，OR）、`cidrs`（数组，OR）、`port`、`network`，不同字段为 AND，至少一个字段。例如：`MATCH,{"domains":["full:a.example","domain:example.org"],"port":"443,8443","network":"tcp"},primary`。`MATCH` 只允许写在 `ruleText` 顶层，不允许出现在 `ruleSets` 正文中。
- `groups` 是可选的“策略别名 → 已配置出口”映射，支持中文别名，不支持嵌套、测速或故障转移。普通规则可用 `DIRECT`、`REJECT`。
- `ruleSets` 是可选的“标识 → 正文”映射。上例的 `blocklist` 必须在其中提供正文。纯域名按后缀匹配；也接受纯 CIDR 或受支持的逐行规则。集合在引用处展开，由外层指定策略，不允许嵌套或 `FINAL`。例如 `GEOIP,CN,DIRECT` 查找 `geoip:cn` 的 CIDR 正文，`GEOSITE,example,primary` 查找 `geosite:example` 的域名正文；不读取 Xray 二进制库或自动下载。

`GEOSITE` 的 `geosite:<小写分类 ID>` 正文来自独立 GeoSite 源转换后的规范规则行（`DOMAIN`/`DOMAIN-SUFFIX`/`DOMAIN-KEYWORD`/`DOMAIN-REGEX`）。正式来源为 Loyalsoldier/v2ray-rules-dat 二进制 `geosite.dat`（v2fly protobuf），也保留第一阶段严格文本源；属性选择 `GEOSITE,category@attr,...` 原样保留，多个 `@attr` 按 AND 语义匹配属性键。大型分类正文可通过可选 `ruleSetFiles` 以路径 + SHA-256 引用（校验摘要、UTF-8、大小后加载到同一 `ruleSets` 编译路径），配置 JSON 本身不包含大型正文；只对 `geosite:` 集合使用 300000 条上限，普通规则文本/文本集合上限不变。不读取旧 Xray dat、不自动联网、不修改旧 JSON。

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

总数不超过 256 行（因此最多下放 253 条 IP 规则）。旧 JSON 模式保持原上限；逐行模式超出部分仍由 Go 判定。v2 下 `reject` 表示交给 Go 重新决策；只有不带端口/网络等条件的明文 IP `direct` 且排在任何仅端口/网络通用规则之前时，才留在原 C 快路径。带条件的 IP 规则以及受更早通用规则影响的 IP `direct` 均编码为 `reject` 交回 Go，避免绕过端口/网络条件或首匹配；53 端口始终由 Go 截获。

## 转发语义

- TCP：双向同时转发，支持客户端先发或服务端先发；一端 EOF 时对支持 `CloseWrite` 的连接传播半关闭；取消或任一方向错误时关闭两端并回收 fd。
- UDP：保持数据报边界，支持双向首包、多出口选择及空闲超时回收（默认 60 秒，包内变量 `udpIdleTimeout` 可在同包测试中调整）。
- `ctx` 取消或 `Close()` 会关闭所有活动连接并取消在途拨号；`Close()` 可重复调用，之后 `Serve` 返回错误。
- 所有方法并发安全，不记录敏感数据。可选 `SetDiagnosticsEnabled(true)` 后 `Engine.Diagnostics()` 返回固定 `key=decimal` 聚合计数（路由决定、代理 TCP 拨号/转发与错误分类、Vision UDP/443 拒绝、DNS 结果等），默认关闭且不含地址、域名、节点或凭证；仅供独立调试包显式开启。

## 测试与验证

本包依赖 `golang.org/x/net/dns/dnsmessage`。在完整模块中执行：

```sh
cd direct-core/engine
go test -race ./route
go vet ./route
```

测试使用本地回环 DNS/代理 stub 与可注入 dialer，覆盖严格 JSON、规则顺序与边界、NativePlan、DNS UDP/TCP、并发、双栈、异常报文、缓存与失效、FakeIP 过期/容量、无系统 DNS 回退、无代理侧 DNS 泄漏、多出口、上下行取消、TCP 半关闭、UDP 空闲回收等。测试不访问外网或真实节点。

## 限制

本包只负责路由与转发编排；VLESS TCP+REALITY+Vision 及 UDP 握手/传输由 `engine/outbound` 实现，Android JNI/C 桥接在 `engine/cmd` 与 `native` 完成。本包不下载订阅；调用方可用 [Java 订阅助手](../../README.md#规则集刷新)。不包含其他协议、链式出口或图形界面。路由条件不支持应用进程/UID、`protocol` 嗅探、`domainStrategy` 额外解析或域名与 IP 同时命中的解析辅助。
