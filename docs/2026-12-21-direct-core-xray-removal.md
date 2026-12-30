# 独立新版物理移除旧 Xray（2026-12-21）

用户确认继续剥离；已存在原版/其他稳定包作为回退，不修改它们。本阶段定义为：当前 `com.v2ray.ang.directtest` APK 不含旧 Xray 运行库、gomobile 绑定或旧 SOCKS-TUN 独立运行库，同时保留当前 Go/C 数据面、Kotlin/Compose UI、节点与规则、首次启动所需数据。普通编译模式独立保留旧适配器供历史版本构建，不混进独立 APK；没有删除历史源码、Git 分支或其他手机包。验收范围 R04/R06/R07/R08/R10。

## 实现及防护
- Gradle direct-test 构建属性仅启用 playstoreDebug；排除整个 `libv2ray.aar`，不把 `libs` 目录中的旧 standalone HEV 加入独立 JNI 搜索路径。普通模式仍保留旧 AAR 和 `src/legacyNative` 适配器。共享 `LegacyCoreContracts` 不依赖 go.Seq/libv2ray，普通适配器向 gomobile 委托，独立适配器没有 JNI 依赖且启动旧核心请求直接失败。
- 三个已打包规则数据文件独立迁移到 `src/directCoreTest/assets`，内容与前一 APK 完全一致（不是在启动时联网下载）。`direct-core/rule-data.sha256` 固定摘要，`direct-core/import-rule-data.py` 可从数据目录或历史数据 ZIP 恢复且校验；独立 APK 构建不需要旧 AAR。数据已单独备份 `~/git/v2rayNG-baselines/2026-12-21-direct-rule-data/`。这些 dat 是公开规则数据，不是旧 Xray 运行库；无协议代码从 AAR 拷入。
- About/CheckUpdate 显示 `Direct Core (Go)`，订阅获取与 TCP 连接测试不依赖 Xray。旧真连接延迟测试明确停用：独立节点页快捷操作改 TCP ping，旧真实代理测速菜单隐藏，调用层显式取消/拒绝；旧证书提取不适用于当前 VLESS REALITY/Shadowsocks 支持范围，显式返回不可用，不产生虚假结果。订阅更新后旧真实延迟测试及后续自动删除/排序不运行，防止把未实现的测速判为无效并删除真实可用节点。未来需要完整真连接测速，应走独立 native 实现而非恢复 Xray。
- 根/代理模式原启动 gate 对独立包仍是禁止；已有正常启动、规则冻结和失败清理语义未修改。旧源代码仅为保留普通编译版本，并未混入独立 native 数据面。

## 验证
- `check-direct-only-apk.py` 对基准 APK RED：`libgojni.so`、`libhev-socks5-tunnel.so` 及三份 DEX 旧绑定。新版 PASS：没有旧二进制、没有 `Llibv2ray/` 与 `Lgo/Seq;` 引用，两个自研 SO、全部三个 dat 摘要一致。基准 61,879,632 bytes；新版 SHA256 `5f975148cfe975e7a8b5840360a5ab57751aaa81fa8d1a114946ef42c40b88c0`。APK 48,726,057 bytes（约 46.5MiB，旧约 59MiB），删掉未压缩 34.9MB 旧 Xray SO 与 0.36MB 旧 HEV SO；仍有 MMKV、AndroidX 等常规 app 原生库。
- 新增 `LegacyCoreIsolationTest` 两条 PASS，既有 `DirectCoreRulesTest` 29 条 PASS；ARM64 构建 38s 成功，Gradle 无常驻 daemon。首轮接口可空类型编译失败已最小修复并重跑通过。
- 真实 USB 设备安装、冷和热两次启动（服务→ready 373/265ms），两个真实蜂窝出口和 Google HTTP206 请求通过，测试后恢复 Wi-Fi=1、VPN=false。独立运行无需 Xray。测试前其他正式包未动。节点页实际 TCP 测速显示延迟并结束；新版设置/规则入口正常。蜂窝追加 accounts.google.com、alidns HTTPS 2xx/3xx，普通出口验证成功；单独的逐请求链式出口服务端证据未测。家中 Wi-Fi 第一次点击按用户配置进入自动暂停，第二次覆盖启动成功，服务到 ready 438ms。新的独立 LAN TCP/UDP 探针重新安装时触发 ColorOS 人工确认界面，取消安装，最终新版 LAN 独立应用实包测量 NOT RUN；不将 Wi-Fi 启动成功或宿主 LAN fixture 替代该项。
- 完整 host gate policy、Go race/vet、LAN fixture、native、JNI/TUN PASS；Android 全量 JVM 因 Gradle 模块缓存突发清空、配置阶段缺失 classpath snapshot 失败，非运行时测试失败。普通版离线兼容性检查也因固定 AGP 插件缓存已丢失而阻塞，在线恢复固定依赖成功，独立全套 378 JVM PASS、ARM64 APK 已重新打包，SHA 与安装包完全一致。原普通构建的本地旧全 ABI AAR 缺少早先实现的 prepareReload；当前源码一次性重建所有四 ABI 成功，旧生成件另存回退；普通 JVM 离线重试 378 条全部 PASS；独立 JVM 同样 378 条 PASS，结合一次完整 host gate 的 policy/engine/LAN/native/JNI-TUN PASS，所有宿主检查均已实测通过（首轮完整 gate 的 Android 环境故障已补跑成功）。官方 Xray MUX/Vision 外部 fixture、完整真机矩阵未运行。

用户要求本地提交。由于原分支历史提交 98587cc4 已包含 AGENTS.md 本地规范差异，创建干净本地快照分支 `codex/direct-core-clean-20261221`（以无该规范差异的 6010b054 为父），原分支与工作区不改写；完整产品快照仅包含代码、测试和文档，不包含规范本地差异或生成二进制。不推送。已归档脱离旧内核的 APK、原 AAR 备份与启动记录；原 APK 仍存在基准目录，可回退。
