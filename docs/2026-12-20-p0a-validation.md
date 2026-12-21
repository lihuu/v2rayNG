# P0-A 验收记录（2026-12-20 晚）

- 分支 `codex/direct-core`，HEAD `6010b054`，Pi 本地未提交的 11 个代码及测试文件。
- Astra 评审：`2026-12-20-astra-architecture-review.md`；本轮仅 P0-A，不删已有协议/旧库/GeoSite，不涉及规则编辑或在线更新。
- 普通 PlaystoreDebug 与 DIRECT_CORE_TEST_BUILD=true 的全量 JVM 测试各 327 项，0 失败；git diff --check 通过。
- 22:27 本机 `./gradlew --offline --no-daemon --console=plain -PDIRECT_CORE_TEST_BUILD=true -PABI_FILTERS=arm64-v8a :app:assemblePlaystoreDebug` 成功，耗时 12s。APK `V2rayNG/app/build/outputs/apk/playstore/debug/v2rayNG_2.4.7-directtest_arm64-v8a.apk`；SHA-256 `7d8eacc97e42b693513b44a750545623f93fbed7ece77754d225d90b773bc3a3`，包名 `com.v2ray.ang.directtest`，versionCode 4000767、versionName 2.4.7。独立 native 库保留旧 AAR 如计划。
- 22:27:20 用户已连接的一加 13T（PKX110），仅 `adb install -r --no-streaming` 更新独立测试包，保留数据和原包；安装成功。
- 22:28:14 从独立测试包 UI 启动，显示已连接；DirectCoreTest 日志明确为 Independent VPN interface established: full dual-stack capture。实际 Android 网络状态存在 TUN IPv4 与 IPv6 地址、0.0.0.0/0 和 ::/0 指向 TUN，DNS 地址 10.10.14.2 和 fc00::10:10:14:2。
- 22:28:29 聚合日志：TUN 入 1890 包、出 378 包，DNS FakeIP 35 次无 SERVFAIL，上游 DNS 0，TCP 代理拨号 41 次成功、0 拨号失败，TCP 代理转发 31 次成功、2 次其他转发错误，Vision UDP443 拒绝 1，未记录具体域名或私密节点。只证明实际流量经新内核，不等同逐站点检测或纯蜂窝验证。
- 从 UI 停止后显示未连接、启动按钮恢复；IPv4/IPv6 TUN 接口均无残留，stop 聚合日志一次。未修改 Wi-Fi、锁屏、原 App 或网关。
- **通过范围**：本次普通启动、双栈 TUN/DNS 真实配置检查、聚合代理/DNS 活动、普通停止。**待验**：两种真实网络分别做完整访问/出口核验，切网/撤销/重复停止异常、服务销毁、失败阻断、规则预检/生效、DoH/Private DNS、性能及功耗。没有提交或推送。
