# V2rayNew 自用代理需求与中断前交接

本页可单独复制到 V2rayNew 项目。依据 2026-12-18 至 12-20 的用户讨论、历史交付记录和已有规格整理。以本对话最后一次有明确交付证据的独立内核 v2 为基线，并收录随后确认的文本规则需求。没有审查其他 Codex 会话的代码，不能据此认定当前项目缺少某项功能。

## 给接手 Agent 的第一条指令

先把这份文档搬进实际项目的文档目录，保留原有实现和用户满意的 UI。核对你正在工作的分支、未提交修改及已经完成的部分，按下方验收项标出「已通过、已有实现待验、缺失、与本文冲突」。只补缺口。不要用历史分支覆盖后续工作，也不要从旧规划重新搭建客户端。用户在外时不连接手机、不尝试无线调试，暂不启动模拟器。需要委派给本地 Pi 时沿用 high。

## 1. 用户最终要的体验

一加 13T、免 Root。平时打开一次 VPN，退到后台，已纳入 VPN 的应用和今后安装的普通应用共用域名规则。同一个浏览器可以同时访问国内直连站、指定机场的站、需要 ISP 落地的站和未列出的站。换机场只换策略绑定。用户日常编辑一行一条的文本，节点凭据和底层 JSON 都不出现在规则里。

1. 未命中走用户选定的默认代理。直连、拒绝、指定出口都要显式配置。节点失效或握手失败不得静默直连，不得偷偷缩短代理链。
2. 优先保证选路正确和连接稳定，随后用可重复指标控制 CPU、待机唤醒和耗电。不要用下载速度或屏幕上的电池百分比代替功耗结论。
3. 已重新设计的 UI 保持不动。日常使用尽量只有一个入口，兼容内核留在高级设置。独立内核经互通和真机验证后再考虑设为默认。历史模式保留供回退和同机对照，一次只运行选中的路径。
4. 目标是复用 DAE、小火箭等已有的域名清单和分流意图。手机不依赖家庭网关，不要求安装 Root、eBPF 或完整 DAE。暂不做 MITM、Tailscale、全量 Xray 协议和配置兼容。

## 2. 中断前的证据和边界

| 历史节点 | 当时已经做到 | 可以据此判断的范围 |
|---|---|---|
| 免 Root RouteProbe | 一加 13T 上重建 VPN 后等待 2 秒，排除路由验证 5 轮 20 步通过。短等待曾观察到约 500 ms 空档 | 可按 IP 排除。不能据此保证按域名动态重建无中断，也未解决共享 CDN IP 混用 |
| V2rayNew 客户端 | 旧总结记载个人分支 `codex/android-personal-fork` 的 `05f0d5a1` 曾安装试用，用户满意 UI | 仅为历史客户端参考，不能代表当前手机版本或新内核接入状态 |
| HEV Direct Demo | 真机测过仅直连的简化路径，数据见第 6 节 | 这组性能数据不属于后来的完整代理内核 |
| 独立内核 v1 | `codex/direct-core` 的 `0634ee66`，独立 Android 库、HEV 直连、双栈和 JNI 检查 | 已形成独立构建与测试入口，保留直连对照 |
| 独立内核 v2 | 本对话交付记录为本地提交 `7bf80560`。HEV、Go、FakeIP、DNS、域名和 IP 规则、命名出口、VLESS + REALITY + Vision、XUDP。四种 ABI 的 `direct-engine.aar` 已构建 | 主机单测、竞态、vet、JNI、两轮模拟 TUN 到两个本地服务端的测试通过。服务端共用协议库。当时尚未接入 App、未对真实 Xray 服务端和手机验收 |
| 逐行规则与订阅 | v2 交付后确认采用下文语法。切换到交接任务前已向本地 Pi high 发出解析器和订阅组件任务 | 未在本次交接中核验产物、提交或集成状态。接手时先查已有工作，不能默认已完成或未开始 |

以上提交均为历史锚点。个人项目倾向于独立演进，后续按需挑选上游安全修复，不要为了对齐本文做整仓同步、回退或再次分叉。

## 3. 规则语言与优先级

主格式采用 Shadowrocket / Surge 风格，兼容 Quantumult X 常用别名。下面是一份目标配置，用于描述行为和验收，策略名、规则集和地理数据都需有本地绑定。示例不含实际节点或订阅密钥。

```ini
[Rule]
# 精确例外放在宽泛规则之前
DOMAIN,video.example.cn,流媒体
DOMAIN-SUFFIX,example.cn,DIRECT
DOMAIN-SUFFIX,openai.com,AI服务
DOMAIN-SUFFIX,chatgpt.com,AI服务
DOMAIN-SUFFIX,youtube.com,流媒体
DOMAIN-KEYWORD,adtracker,REJECT
DOMAIN-REGEX,^cdn[0-9]+[.]example[.]org$,流媒体
RULE-SET,开发站点,开发工具
GEOSITE,google,默认代理
IP-CIDR,192.168.0.0/16,DIRECT,no-resolve
IP-CIDR6,fd12:3456::/32,DIRECT,no-resolve
GEOIP,CN,DIRECT
FINAL,默认代理
```

| 主写法 | 可接受的写法或来源 | 语义 |
|---|---|---|
| `[Rule]` | `[filter_local]` 或纯规则正文 | 支持空行、整行注释、常见换行和 UTF-8 BOM |
| `DOMAIN` | `HOST` | 精确域名，大小写及尾点归一化 |
| `DOMAIN-SUFFIX` | `HOST-SUFFIX` | 匹配自身或点分子域，不能误中 `badexample.cn` |
| `DOMAIN-KEYWORD` | `HOST-KEYWORD` | 域名包含指定文本 |
| `DOMAIN-REGEX` | 可扩展 `HOST-REGEX` | 预编译，非法表达式给出行号，不能按逗号误拆量词 |
| `IP-CIDR`、`IP-CIDR6` | IPv6 别名 `IP6-CIDR` | 区分地址族。`no-resolve` 禁止为了匹配而额外查 DNS |
| `RULE-SET` | 名称或已明确订阅的 HTTPS 来源 | 在引用位置匹配，本机指定策略 |
| `GEOIP`、`GEOSITE` | 本地绑定的国家 IP 集或分类域名集 | 必须说明实际支持的数据格式。文本集合适配不等于兼容 Xray 二进制 dat |
| `FINAL` | 末尾唯一一条 | 指向有效默认代理或代理策略组，不能悄悄丢弃缺失的兜底 |

**按适用规则从上至下，第一条命中即停止。** 精确规则不自动压过前面的后缀，规则集也不自动压过手写规则。FakeIP 反查恢复域名后用域名身份选路，合成地址不能作为真实 IP 命中直连。只有真实 IP 时按 IP 规则或默认代理处理。当前轻量模式不为代理域名额外做本地解析，不能假设仅写 `GEOIP,CN` 就覆盖全部国内域名。

建议首版把规则文本、已下载集合和策略绑定作为三个独立输入。内部可以继续生成结构化配置，旧版 JSON 保留回归入口。前次给 Pi 的候选字段为 `ruleText`、`ruleSets`、`groups`，与旧版 `rules` 和 `default` 区分。实际项目已有等效接口时优先沿用。手写规则遇到未知类型、非法网段、缺失集合、未知出口或重复 FINAL 时指出来源、行号和原因，保留上次有效配置。

## 4. 节点、策略组、规则集分别维护

- 节点订阅负责连接参数。用稳定身份关联节点，处理重名、改名、删除和失效，不依赖列表下标。规则只引用节点或策略的可读名称。
- 策略组负责出口选择。先支持手动指定成员及独立节点，再按需要增加自动测速、故障转移。把固定别名映射到节点只能证明手动选择可用。
- 一个典型绑定是「AI服务」走机场首跳再经 ISP 落地，「流媒体」只走机场，不再加第二跳。两个独立节点分别可用不能证明串联成功。链式代理要验证首跳、末跳和失败行为，协议按实际节点补齐。
- 规则订阅负责匹配内容，先支持 HTTPS 手动刷新。远端自带策略时由本机绑定覆盖，避免远端改变出口。支持纯域名、CIDR 和常用规则行，明确报告有效、去重、忽略和错误条数。拒绝递归引用及远端 FINAL 改写本地兜底。
- 刷新先下载、解析、校验依赖和完整候选配置，成功才原子替换并让运行中的内核生效。失败、空响应、错误页面、超限、出口丢失或落盘失败均保留旧版。保留规则位置、启停、锁定、出口及其他订阅。确认重启后仍有效，区分下载成功与当前内核已生效。
- 预览给出来源、命中行、策略和预计出口。真实连接单独核对命中、出口链、失败原因。默认只留脱敏统计，按需短时诊断。日志和示例不能含 UUID、订阅令牌、节点密钥或完整私有配置。

## 5. 独立内核的技术边界

Android VpnService 建立 TUN，排除 VPN 应用自身以防回环。HEV/lwIP 接收流量。普通 IP 明确命中直连时留在 C 快路径。DNS、FakeIP 和代理流量通过进程内 socketpair 交给 Go。保留现有协议库，不自行实现加密或维护完整 Xray 分叉。基础出站优先 VLESS over TCP + REALITY + Vision，保留无 Vision 的 REALITY 组合。兼容内核若不能无损表达某条规则，应提前指出。

- TCP/UDP 53 的 A、AAAA 查询由本地 FakeIP 处理。代理域名交给服务端解析。直连域名才查询指定上游。拒绝域名、未知或过期 FakeIP、代理失败均不能退回直连。加密 DNS、应用自带解析和缓存命中可能只有真实 IP，要明确显示识别边界。
- 历史 v2 的限制包括节点服务器用字面 IP、Vision 拒绝 UDP 443、其他 UDP 依赖 XUDP、FakeIP 不持久化。大规则集需验证容量、启动成本和首条匹配，不能因 C 快路径条数有限而丢弃后续规则。
- 这里的 Direct 仍经过 TUN。去掉本地 SOCKS 后仍有用户态处理和复制。按 IP 排除 VPN 属于另一个实验，默认关闭，须单独解决共享地址、双栈、TTL、撤销和重建期间的长连接问题。

## 6. 验收顺序与性能基线

| 顺序 | 验收操作 | 通过条件 |
|---|---|---|
| 1 | 导入两种风格的等价规则，改变精确项与后缀项的顺序 | 首条命中可预测，预览与真实新连接一致，未命中走默认代理 |
| 2 | 两个应用访问同一域名，同一应用访问多个域名，加入共享 CDN 和 A/AAAA | 按域名分别到达指定出口，拒绝规则无外连，FakeIP 不误投 |
| 3 | 更新规则集，模拟坏响应、节点失效、重启及改绑 | 失败不污染旧版，成功可从实际连接证实，改绑无需重写规则 |
| 4 | 独立 Xray 服务端验证 TCP、Vision、XUDP、错误凭据及断网 | 记录服务端实际目标和响应，失败无直连泄漏。再测真实单跳和 ISP 链 |
| 5 | 设备可用且允许实测后，再切 Wi-Fi/蜂窝、熄屏、撤销 VPN、重复启停 | 无回环、残留连接和异常唤醒，兼容路径可切回 |

历史一加 13T 局域网 TCP 下载 300 MiB，限速 5 MiB/s。进程 CPU 秒/GiB 分别为 HEV + Xray 18.72、Xray 原生 TUN 44.07、仅 Direct Demo 8.70。Direct 只有一轮，进程不同且中途亮屏，同时移除了 SOCKS 和 Xray。不能据此归因给某一项，更不能把 CPU 降幅当作省电比例。完整新内核没有这组真机结果。

后续固定同机、网络、负载、熄屏后台和温度条件，按 ABBA 交替跑，另跑 AA 估计噪声。分别测空闲、Direct、加密单跳、链式代理、UDP。核对完成字节和 TUN 计数，记录用户态及内核态 CPU 秒/GiB、吞吐、唤醒和失败率。整机 mAh/GiB 拔电后单测，差异在噪声内就延长负载或重测。历史 Direct 目标低于 15 CPU 秒/GiB，不套用到加密代理。

## 7. 原始资料索引

这些是本机历史路径，搬走本文后仍可按需查阅。旧资料中的阶段计划与后续决策有差异时，以本页记录的用户取舍及实际项目后续明确变更为准。

- 本文原件 `/Users/lihu/git/dae-config/docs/superpowers/handoffs/2026-12-20-v2raynew-requirements-handoff.md`
- 13:34 前的探索、真机实验和证据索引 `/Users/lihu/git/dae-config/docs/superpowers/handoffs/2026-12-20-android-ebpf-codex-conversation-summary.md`
- 早期产品规划 `/Users/lihu/git/dae-config/docs/superpowers/specs/2026-12-18-android-domain-proxy.md`
- 早期开发计划 `/Users/lihu/git/dae-config/docs/superpowers/plans/2026-12-18-android-domain-proxy.md`
- 历史应用路线图及交接 `/Users/lihu/git/v2rayNG/.worktrees/codex-direct-core/docs/android-function-roadmap.md`、`/Users/lihu/git/v2rayNG/.worktrees/codex-direct-core/docs/android-agent-handoff.md`
- 独立内核规格 `/Users/lihu/git/v2rayNG/.worktrees/codex-direct-core/docs/direct-core-spec.md`、`/Users/lihu/git/v2rayNG/.worktrees/codex-direct-core/docs/direct-core-v2.md`
