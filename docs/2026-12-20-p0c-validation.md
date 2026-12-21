# P0-C 本地验收（2026-12-20 23:10）

- Pi 完成并正常退出（0），保留分支 codex/direct-core/6010b054 的 P0-A/B 改动和全部既有 docs；未提交、推送或删除旧 Xray/GeoSite/协议库。
- 新增 DirectCoreRules.kt、DirectCoreRuleEditor.kt、DirectCoreRulesTest.kt；改 DirectCoreProfileMapper、DirectCoreConfigPlanner、DirectCoreExperimentalBackend、CoreServiceManager、LauncherManager、CoreVpnService、RoutingSettingActivity。仅 directtest 使用新规则入口，普通版保留原路径和 UI。
- 规则文本、本地集合、策略别名绑定稳定 GUID、DNS/MTU、草稿/待启用/最后成功/活动快照存储；Go preflight/explain 接入，节点域名预检不拨号并显示待解析、缺失/歧义/隐式链阻止；运行中保存仅待下次启动；显式空白模式保留并优先（页面提示）。
- 新增 18 项定向测试通过；普通/独立测试版 JVM 各 61 套/345 项、0 失败/错误；最终 `--offline --no-daemon` 构建通过，git diff --check 通过。
- 复用 P0-B 四 ABI AAR：f934f348394c5a2d930e01651c62952d94aa64a6a4170f251957388fcbbf305c。独立 APK `V2rayNG/app/build/outputs/apk/playstore/debug/v2rayNG_2.4.7-directtest_arm64-v8a.apk`，SHA-256 c944fbf9f2d53b13dbb25088160591eb61dee93d5e6496e5bc27dcf264c50a0f，包名 com.v2ray.ang.directtest，versionName 2.4.7，versionCode 4000767。
- UI：独立测试包 设置/首页→分流策略与规则→独立文本规则（测试版）；内核测试保留 Blank 与聚合诊断。首次试用规则模式应关闭 Blank、编辑并预检/保存、启动、核对实际出口。JVM 用注入预检/预览验证状态机，真实 Go JNI 已在 P0-B 宿主测试验证。
- 未安装真机/模拟器，未验证独立规则产品入口实际启动与双出口；远程更新、跨代 FakeIP 热更新、性能、P0-D 物理剥离均尚未做。

## 真机验收补记（2026-12-20 23:30）
- 独立 APK SHA-256 与本地构建一致，覆盖安装至 com.v2ray.ang.directtest 成功；版本 2.4.7/4000767，原 APP 未操作。
- ADB 默认服务 5037 仅见无线；Mac USB 枚举到一加 13T，已有独立 ADB 5041 持有 USB，直接使用该服务的有线 transport。经用户指示关闭手机 Wi-Fi；USB 仍可用，移动网络 agent 存在、Wi-Fi 网络 agent 不存在。
- 真机编辑一条合成 REJECT 域名规则与 FINAL 指向手动绑定策略；第一个候选节点不兼容被预检正确拒绝，第二候选预检通过（pending_resolution，待启用 v1）。Go JNI 命中预览返回 reject、REJECT、ruleText 第 1 行。
- 真机启动后版本状态为草稿 v1、待启用无、最后成功 v1、当前运行 v1。移动网络下 Google 首页实际加载，代理 TCP 拨号成功 34、失败 0；访问合成拒绝域名时 Chrome 显示无法访问，DNS 拒绝计数 0→114，结果与预览一致。计数为聚合、非逐请求归因。
- 已验证规则启动、策略绑定、拒绝和默认代理；双出口不同真实节点、DIRECT、跨代 FakeIP、性能和旧 Xray 物理剥离仍未验收。未提交或推送。
