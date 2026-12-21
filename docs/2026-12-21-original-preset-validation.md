# 原版预置规则快速交付（2026-12-21 00:21）

- 用户明确要求复用 v2rayNG 原预置规则，直接内置首启可用，不让用户手动添加或先下载。中国白名单是原 SettingsManager 默认。按资产 `custom_routing_white` 和 `custom_routing_global` 原顺序生成对应独立文本规则（UDP443、Google、LAN IP/域名、国内DNS IP/域名、中国IP/域名、FINAL）。已有自定义规则不静默覆盖；仅首次或之前的合成测试草稿自动加载，沿用之前测试绑定或选择节点。中国白名单/全局按钮可主动切换并预检存为待启动。
- 复用 APK 已有的 `assets/geoip-only-cn-private.dat`（CN 5424 CIDR、private 28 CIDR），独立有界 protobuf 解析并生成规则集合；复用 APK 已有的 `assets/geosite.dat`（11723643字节）作为无联网有效缓存时的内置基线。未新增数据包体、未调用 Xray 运行时。已有损坏缓存拒绝，不掩盖错误；Loyalsoldier 下载状态与内置数据版本区分，更新仍保留已有有效缓存。GeoIP 独立自动联网更新尚未实现，当前只使用原包内置 CN/private 基线。不能声称旧黑名单、伊朗/俄罗斯白名单完全迁入（黑名单含协议嗅探、FINAL DIRECT 等尚待明确支持）。
- 仅 Kotlin/App 改动，复用已有 ARM64 AAR，定向 DirectCoreRulesTest 24 项通过；`bash direct-core/dev-arm64.sh :app:testPlaystoreDebugUnitTest --tests com.v2ray.ang.core.DirectCoreRulesTest :app:assemblePlaystoreDebug` 成功，21秒。APK SHA256 34e6333a8c0e59ec09ff6b94f1ee3ccf220ec07c5e4287143d37a7fba676b773；有线 USB ADB 覆盖安装独立包成功 00:21:11。
- 真机进入独立规则页自动加载原默认中国白名单，不依赖网络下载和手工添加；预检通过并生成草稿 v2/待启用 v2，最后成功 v1，当前未运行。用户自行启动验证；实际 LAN/GeoSite/CN 分流运行和联网还未验证。
- 未操作原 App、未改家庭网关、未提交推送。
