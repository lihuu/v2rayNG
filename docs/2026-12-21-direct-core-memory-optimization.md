# 内存与启动编译优化复测（2026-12-21）

## 实现
- `ruleSink` 直接建精确域名、后缀、CIDR 索引，保留正则/关键词顺序扫描；完整 destination 值（包含 alias）只保留一份共享不可变实例，不再展开为每条规则的独立大对象。native plan 单独保留前 253 个 IP 条目；后续所有匹配仍在 Go。保留原始优先级、条件、source line、DNS/FakeIP 与链式出口语义。
- 规则集解析按输入行数与上限预分配，去掉未使用的每条规则去重字符串字段。
- 保存、预览仍完整 native preflight/explain。启动阶段冻结当前节点、验证 pinned GeoSite、检查配置形状与大小，实际原生 start 对已解析端点的完整配置做一次校验编译；失败 teardown TUN，只有实际运行成功才记录激活。移除启动内两次编译；不声称实现跨进程持久化编译缓存。

## 主机真实规则堆对照

| 真实 108,260 条 GeoSite | 优化前 | 优化后 |
|---|---:|---:|
| GC 后存活堆 | 76.5 MiB | 16.1 MiB |
| 预检+启动累计分配（不含构造实验输入） | 673.4 MiB | 193.0 MiB |
| 单次激活累计分配 | 336.7 MiB | 96.5 MiB |
| GC 后 HeapSys | 239.3 MiB | 47.3 MiB |

新增 `TestLargeGeoSiteCompilationMemoryBudget`，3万条规则编译分配限 40 MiB，旧实现 RED 90.6 MiB，新实现 PASS；同时断言末尾规则/source line 可达。JVM 启动前重复预检断言 RED、改动后 PASS。Go full race/vet 和项目 --full 的 policy/engine/LAN fixture/JVM 373测试/native 均 PASS；首次 JNI/TUN 第二轮已知 XUDP 回包超时，使用同 HEV/JDK/离线依赖原样复跑全部 PASS，记录为间歇失败，不宣称已修复。官方 Xray MUX 外部 fixture、完整真机生命周期矩阵等未运行。

APK `9b4609dcd0810958831271cc3b63d56433655aaac0edddd307d505ec4ec333dc`，16:04:06 USB 安装；ARM64 包含 `libdcengine.so`/`libdirectcore.so`、`libgojni.so`/`libhev-socks5-tunnel.so`（未包含 standalone root `libhevsockstun.so`，此轮不验证 root）。Gradle --no-daemon；构建后无常驻 Gradle/Kotlin daemon。

## 真机 ABBA （同机、同节点、同出口、20s 空闲、1 MiB/s 固定12 MiB Google HTTP206）

| 轮次 | 内核 | 空闲 CPU 全App/VPN(s) | 传输 CPU 全App/VPN(s) | 空闲 PSS 全App/VPN MiB | 传输后 PSS 全App/VPN MiB | 传输后 PSS+swap 全App MiB | 下载(s) | 温度°C |
|--|--|--:|--:|--:|--:|--:|--:|--:|
|1|旧|1.10/0.67|0.68/0.43|264.2/137.7|261.8/137.7|321.3|11.928|23.7|
|2|新|0.87/0.20|0.75/0.34|276.4/163.4|271.6/161.2|311.0|11.983|23.9|
|3|新|0.82/0.24|0.80/0.46|285.2/173.0|284.4/174.6|329.3|11.922|24.1|
|4|旧|0.99/0.55|0.66/0.39|257.8/132.0|256.6/132.9|315.9|11.960|24.2|

VPN传输后 PSS：之前新 307.5 MiB，本次新 167.9 MiB（-45.4%），同期旧 135.3 MiB；整 App 新432.1→278.0 MiB（-35.7%），同期旧259.2 MiB；整 App PSS+swap 新320.1 vs 旧318.6 MiB。VPN传输CPU同期0.40 vs 0.41s（近似）；空闲0.22 vs 0.61s，样本数少、旧基线漂移，不做确定收益判断。全 App 传输CPU0.775 vs 0.67s，仍需高吞吐测量。

## 空闲稳定内存分类复测

|时点|优化前 VPN PSS|优化后 VPN PSS|旧版 VPN PSS（前轮）|
|---|---:|---:|---:|
|5s|337.9|186.2|135.0|
|25s|241.8|146.5|136.1|
|60s|243.9|142.4|136.2|

60s 新 Unknown PSS 141.2→45.9 MiB，原旧26.0 MiB。新与旧总稳定差6.2 MiB，仍略高；不是电量结论。WiFi/VPN/旧测试包节点已恢复。未测真实电量、峰值吞吐、完整手机生命周期边界、跨进程持久化编译缓存。下一步按需求继续测真实启动总耗时、带宽、高负载 CPU 与长时间电量；仅当必要再进一步优化 Go 匿名堆和 UI/Dalvik。
