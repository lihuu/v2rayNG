# 原预置模式局域网兼容修复（2026-12-21）

用户 00:26 报告独立 VPN 启用后本地语音输入不可用。先前新内核把全部双栈流量捕获进 TUN；旧版默认允许 OS 层局域网绕过。恢复原预置模式且原 LAN 跳过设置非关闭时的 OS 层直连：IPv4 私网、link-local、组播、有限广播与 IPv6 ULA、link-local、组播排除；FakeIP IPv4/IPv6 以及隧道 DNS IPv4/IPv6 保持捕获。普通自定义规则与 Blank 对照保留全量 TUN，不改变用户自定义拒绝的优先级。LAN 通过 Android 底层路由，不经过 Go/C 分流；必须在 UI 中说明该边界。简化规则页：预置模式优先，高级文本/数据/预览折叠。

- 快速 ARM64 AAR 复用；DirectCoreVpnPolicyTest 专项通过，新增覆盖私网/组播绕过及公网/FakeIP/tunnel DNS 捕获；Gradle 32s。APK SHA256 939505d09e786c586a6a930768062667b812ddffe23e80e1f6b22f4a35be929e。
- USB 独立测试包安装成功 00:30:47，原 APP 未触碰；用户亲自确认“现在好了”。
- 手机 Wi-Fi LAN 基线与 VPN 启用后 Android shell 发往 Mac 临时 HTTP 测试端点均收到 200。Shell UID 测试不能替代第三方 App 行为证据；用户语音具体协议未读、未确认。实际 tun 路由显示 196.0.0.0/6（涵盖 IPv4 FakeIP）、10.10.14.2、fc00::10:10:14:2、fd00:198:18::/96；VPN 服务前台运行。保留用户当前连接，未再重启。
- 启动延迟代码审查：编辑器 queuePending 预检后，CoreVpnService.onStartCommand 再 prepareRuleSession -> validateCandidate -> Go Preflight（完整 parseConfigOptions/索引），随后 CoreServiceManager worker buildActivationConfig 再由 Go New 编译。先前大分类已固定内容地址与 SHA，但每次启动重复验证与编译，且 onStartCommand 同步执行包含重工作。实际各阶段耗时尚未埋点；优化应先测量，再减少重复工作/将主线程重工作移到 worker，保留已固定快照的文件完整性、有效节点验证、失效关闭。没有在用户本次连接运行时做此修改。

未提交/推送，未改变原 App/家庭网关或删除旧库。
