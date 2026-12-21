# 2026-12-21 内核基准与后续 Rust 探索决策

## 当前产品方向（用户 16:45 确认）

目前继续优化现有 C/Go direct-core；不立即切换 Rust，不重写 UI，不增加一个完整的第三方代理应用。保留已经实现的产品行为、新界面、配置、规则与测试。Rust 是独立实验方向，不是已确定的替换实现。

当前方案与早期 `TUN -> HEV/tun2socks -> 本地代理 -> 旧 Xray` 方案不同：独立 direct-core 使用现有 Android VpnService 壳，C/HEV/lwIP 接管 TUN；直连允许的快路径在 C，其他需要 DNS、域名规则、出站协议的连接通过私有 Unix socketpair 交 Go engine。Go 只复用成熟协议/网络组件，不启动完整 Xray 或 sing-box 服务；这仍是 C 与 Go 两层协作，不等于整个网络栈都写在 Go 或一个语言里。保留这个直接数据面边界，避免回到额外本地 SOCKS 代理的架构。测试 APK 尚含旧 Xray 动态库，不能称完全剥离。

## 冻结的实测基准（不是最终验收）

- 工作树 `codex/direct-core`，基准 HEAD `5d189e18` 加上截至本记录时的已验证和待验证工作树变更；独立 APK `com.v2ray.ang.directtest`，2.4.7，ARM64，SHA256 `9b4609dcd0810958831271cc3b63d56433655aaac0edddd307d505ec4ec333dc`（16:04 USB 安装）。保留本地源码增量、未跟踪有效文件、APK 及脱敏实测原始值。完整矩阵尚未通过，不宣称 release ready。
- [优化复测方法与四轮数据](2026-12-21-direct-core-memory-optimization.md)、[首轮 ABBA](2026-12-21-direct-core-resource-benchmark.md)、[内存诊断](2026-12-21-direct-core-memory-diagnosis.md)、[Astra 独立评审](2026-12-21-astra-performance-review.md)、[回归门禁](direct-core-regression-gate.md)。

| 指标 | 优化前新内核 | 优化后新内核 | 旧版对照 |
|---|---:|---:|---:|
| VPN 空闲60s PSS | 243.9 MiB | 142.4 MiB | 136.2 MiB（前轮） |
| VPN 传输后 PSS | 307.5 MiB | 167.9 MiB | 135.3 MiB（同期） |
| 全 App 传输后 PSS | 432.1 MiB | 278.0 MiB | 259.2 MiB |
| 全 App PSS+swap | 489.5 MiB | 320.1 MiB | 318.6 MiB |
| Go 存活堆（宿主真实108260条规则） | 76.5 MiB | 16.1 MiB | 不适用 |
| VPN 传输 CPU 秒（12 MiB低速） | 0.345 | 0.40 | 0.41（同期） |
| 全 App 传输 CPU 秒（12 MiB低速） | 0.655 | 0.775 | 0.67（同期） |

以上为 debug 包、同设备与节点、四轮 ABBA 低速实验（60s 内存仅前后单独分类）；CPU 小样本和充电不代表真实续航。实际启动总耗时、高吞吐、断电长时电量、全设备矩阵未完成。不得使用 Direct Demo 的50% CPU 结果作为完整内核结论。

## 后续 Rust 独立实验的原则

1. **一个稳定的 Android 壳，多套可替换内核实现**。Kotlin/Compose 保持当前 UI、导航、节点与配置编辑、Wi-Fi 守护、备份恢复及 VpnService 所有权。复用已有产品领域模型和稳定配置合同，不把某个内核的复杂 JSON/YAML 变成用户直接配置格式。
2. 若启动 Rust 探索，从冻结的有效基准新建独立 Git worktree/分支和独立测试包，保留现有 C/Go 内核可运行。现阶段不创建 Rust worktree、不改当前代码。Rust 不引入整个 Xray-Rust/shoes 运行时作为产品的必然前提；先考察协议实现能否独立复用。
3. 评估 [xray-rust](https://github.com/aimalygin/xray-rust)、[shoes](https://github.com/cfal/shoes)、[shadowsocks-rust](https://github.com/shadowsocks/shadowsocks-rust) 的包/模块级依赖图、许可证、维护、兼容与安全审计 evidence。优先成熟协议库，不自己重写密码学或牺牲认证。xray-rust 已有 AAR 和公开基准，但其文档仍有 IPv6 FakeIP、某些链路组合限制；shoes 支持多协议链路与 GeoSite，具体发行版本与组合需实证，不把开发版文档视为验收。
4. 独立数据面原则不变：TUN 文件描述符由 Android 授权与生命周期控制，避免新增本地 SOCKS 中转或完整旧代理服务。先划出可替换的 TCP/UDP、DNS、路由、协议拨号及统计/生命周期契约；是否保留 HEV/lwIP 或用 Rust 网络栈须通过对照决定，不预设语言即性能。不得静默不支持、故障降级到 DIRECT 或旧内核。
5. 以现有产品行为为验收参照：双栈 TUN、规则首匹配/只读规则源、直连真实 DNS/代理 FakeIP、LAN、VLESS/REALITY/Vision、SS2022、两跳链与身份/实际出口、Wi-Fi 自动暂停手动覆盖、启停切网清理。任何缺失必须列入差距。用同 UI、相同节点/规则/负载、同设备和构建方式对照 Go/Rust，而非比较不同 APK 或作者主机 benchmark。
6. 决策目标：性能大致相当时可保留现有更简洁产品；如果新内核持续更耗电或高负载性能退化，定位原因并优化，若无可验证收益再考虑替代。不要为了使用 Rust 而牺牲功能或重复开发。

## 当前 Go 内核下一轮

遵循评审先修可靠性关键路径（启动失败、切网、竞态、链成员身份、XUDP 间歇故障），同时将性能问题拆分为后台 VPN daemon 与 App 主进程。测真实冷/热启动、高吞吐 CPU/每 GiB、锁屏长时电量和内存，依据数据再选择优化（尤其主进程后台初始化/通知/诊断等活动；不能仅凭语言或 PSS 就断言耗电）。具体优化任务单独指定，不能混入冻结基准。
