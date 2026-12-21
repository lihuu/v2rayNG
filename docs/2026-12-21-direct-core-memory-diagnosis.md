# Direct-core 内存定位（2026-12-21）

## 真机分类（VPN :daemon PSS，MiB）

同机 USB ADB、Android 17、蜂窝网络、后台空闲，连续从启动后取样。两包原有配置不改；旧节点和新默认节点不同，此处仅比较闲置内存分类，不比较流量成本。

| 时点 | 旧 PSS | 新 PSS | 旧 Unknown PSS | 新 Unknown PSS | 旧 Dalvik Heap PSS | 新 Dalvik Heap PSS |
|---|---:|---:|---:|---:|---:|---:|
| ~5s | 135.0 | 337.9 | 21.2 | 201.1 | 3.1 | 45.2 |
| ~25s | 136.1 | 241.8 | 25.5 | 140.8 | 2.9 | 9.5 |
| ~60s | 136.2 | 243.9 | 26.0 | 141.2 | 2.9 | 9.9 |

新内核的长期偏高主要出现在 Android `Unknown` 分类，60s 新旧差 ~115 MiB；不能把此分类全部认定为 Go 堆。启动 Dalvik 大对象也显著回落，符合临时分配，但不代表泄漏。60s 旧 `.so mmap` PSS 比新高，不能用二进制大小替代运行内存。真实耗电未测，不能从 PSS 推断倍数。

## 同引擎、真实规则文件的宿主 Go 堆剖析

使用公开 GeoSite 物化文件（108,260 行、2,876,870 bytes、SHA256 `25b67f21ea263a3e8cd6b809ce328c1729b5d02e07af90ecc65f9de912b87ff0`），虚拟 VLESS 节点、`GEOSITE,cn,DIRECT` + `FINAL,primary`，不联网，不读取私人节点配置。`route.Preflight` 后 `route.New` 模拟当前启动中的重复编译，`runtime.ReadMemStats`/`runtime.GC`/`pprof`。无规则对照 GC 后 0.4 MiB。实际手机配置含其他规则及运行时开销，本实验不是手机 PSS 等值换算。

- 真实文件：预检增加 336.7 MiB 累计分配，启动再增加 336.7 MiB；总临时/存活分配约 673.4 MiB（不是峰值内存）。GC 后存活堆 76.5 MiB；heap_sys 239.3 MiB、heap_released 90.2 MiB；强制 scavenging 后 released 158.8 MiB。Go 页归还存在时间差。
- `pprof inuse_space`（抽样）：`ruleSink.appendLogical` 37.30 MiB、`addStringRule` 27.29 MiB，合计 90.51% 的抽样存活堆。`alloc_space` 主要为 appendLogical 363.99 MiB、parseSetBody 155.03 MiB、addStringRule 76.51 MiB（含预检与实际启动）。10.8 万条合成规则独立复现相同热点。
- 源码：`route/config.go` `Engine.domainRules/ipRules` 与 exact/suffix/IP maps 同时保留；`rules.go` `buildIndexes` 将大 `orderedRule` 整体再次复制；`destination` 内嵌 `outbound.Config`（多字符串字段），即使 DIRECT 也占结构体空间。`DirectCoreConfigPlanner.prepareRuleSession` 每次连接先预检，之后 `buildIndependent` + 原生启动再次编译。
- 临时独立副本验证：只在 `buildIndexes()` 后释放原展开数组（不改产品代码），真实文件 GC 后 heap 76.5→39.1 MiB（-49%）；累计分配几乎不变。这证明双份保留是一个可消除的根因，但并未验证手机 PSS 改善，也未执行产品回归。无规则/完整数据的 Go heap 指标均应成为后续回归用例。

## 后续设计方向

1. 将共享出口/动作与匹配条件分离，索引保存轻量规则 ID 或小结构，仅一份共享出口配置；不改优先级、端口/协议条件、source line、FakeIP、链式代理语义。
2. 构建时预分配/直接构建索引并及时丢弃 staging 数据；不保留重复域名/IP数组。不以强制 GC 或调参掩盖分配问题。
3. 配置/GeoSite 版本变化时编译，缓存不可变规则索引，启动重用（必须保证文件 SHA、完整配置标识和节点变化等失效条件；切换/失败/并发测试）。先避免重复编译，再测端到端启动。
4. 复用既有真机 ABBA、低/高吞吐、长时空闲、多次启动；再测真实耗电。不通过性能门槛不宣称内核已整体优化。

本次定位未修改产品代码，未改变测试包配置，VPN 已停止，Wi-Fi 已重新启用。主机临时 profile/复现源码保存在 /tmp/direct-core-mem-host；真机 meminfo 快照在 /tmp/direct-core-mem-20261221。
