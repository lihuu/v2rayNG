# 独立 Android 内核 · 第一阶段 Direct

目标是把一次性的 HEV Direct 验证变成可复用、可测试的 Android 原生模块。在个人版 V2rayNew 旁独立构建，沿用 VpnService 的 TUN fd。无需 root，不 fork Xray，不接管现有用户配置，不改现有模式、UI、发布包或 submodule 指针。用户明确本轮不使用手机或模拟器。

## 数据通路

应用 → VpnService → HEV/lwIP → 规则 → Direct socket 或 Reject。保留原有调度、缓冲和大包逻辑。TCP 连接和 UDP 数据报直接发送到原始 IP 和端口，不能建立本地 SOCKS 连接、发送握手或经 Xray。支持 IPv4、IPv6。UDP 需逐目标隔离，返回正确源地址和端口，处理超时、丢包、关闭。不允许把一个客户端的不同目标误送到第一个目标。TCP 保持半关闭和背压。使用原版 HEV 固定 gitlink，构建时在临时副本应用补丁，原始源码不变。

## 简化配置和边界

Go 实现独立配置编译器。输入为严格 JSON，仅 version=1、mtu（1280..9000）、rules（有序数组，最多 256 条）、default（必填 direct 或 reject）。每条为 cidr、network（tcp/udp/any）、action（direct/reject）。首条命中生效。拒绝未知、缺失、重复、无效、非规范 CIDR、未支持的代理动作和多余输入。建议默认 reject。示例仅允许文档网段。

```json
{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"direct"}],"default":"reject"}
```

只在启动前编译一次。Go 生成可直接传给独立 native 模块的 UTF-8 配置文件。第一行到最后一行采用下述严格 ASCII 语法，每行含末尾 LF，单空格分隔，无空行。C 端独立校验，无效则启动失败。规则在 C 中按序匹配，不在数据热路径跨 JNI 或 cgo。Go 提供可供 gomobile 调用的 Compile(string) (string,error) 和宿主 CLI。Android 侧可以直接加载预编译配置。

```
direct-v1 1500 reject
tcp 192.0.2.0/24 direct
```

Android 调用方将自身包排除于 VPN（或只纳入测试应用），否则拒绝启动，避免套娃。明确 fd 所有权、退出和重启、启动错误、计数。独立库名、JNI 类名。配置不包含历史测试地址、节点和凭据。Direct 仅处理明确允许的 IP，不可作为代理失败的隐式回退。DNS 仅作为获准的普通流量，无域名识别。

## 验收

- 本地 Go 单元测试、race、配置到 C 的合同测试，宿主 Linux/macOS 本地回环的原始数据交换，拒绝路径、关闭与异常测试。禁止连接外部业务目标。
- 固定 HEV 74a76b9eca60f34b72f333f8664d353a0c9adf20，NDK 编译 Android 动态库，至少验证 arm64，尽可能覆盖全部项目 ABI。检查 JNI 及架构。交付可复现脚本、Android 接入方法、测试结果和未测边界。不能把编译通过写成设备通过。
- 下次设备可用后再做真机回归。此前 300 MiB、5 MiB/s 局域网 TCP 历史值为 HEV+Xray 18.72、Xray TUN 44.07、Direct Demo 8.70 进程 CPU 秒/GiB。Direct 只有一轮且中途亮屏、进程不同，同时移除了 Xray 和 SOCKS。不能归因于单项或推算电池。将来熄屏同机、同网络、同进程口径 ABBA 重测，记录 TUN 字节、传输完整性、用户态和内核态 CPU、空闲增量、唤醒。目标低于 15 CPU 秒/GiB。
- 后续里程碑才接入域名策略、FakeIP、真实代理出站和链式出口。优先复用独立协议库，真实代理流量另行评测。正式客户端启用前必须有可回滚开关和完整 VPN 生命周期验证。
