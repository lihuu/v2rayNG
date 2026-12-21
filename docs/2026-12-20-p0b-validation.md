# P0-B 本地源码验收（2026-12-20 晚）

- 基线 codex/direct-core / 6010b054，保留 P0-A 11 个未提交文件和之前 docs。Pi 于 22:29 启动，22:38 模型连接中断后退出；规则核心、预检、JNI 源码已落地，未取得 Pi 最终报告。
- 已实现现有 Go 匹配器的预检/Explain、远端规则集本地策略覆盖及来源/统计、条件拒绝的 DNS 例外、无 TUN JNI 调用及 UTF-8 边界。新增 route/p0b_test.go、route/preflight.go、checks/CheckPreflight.java 等。P0-C UI 不在本轮。
- 接续验证发现 pending_resolution 响应错误省略 configReady=false；只修正该序列化标签。全量复跑发现引擎关闭与 relay EOF 的已有竞态，修正关闭/取消结果以及共享路由决策中拒绝统计。
- 本机离线 Go：关闭回归 race 20 次通过；全量 go test -race -tags with_utls -count=1 ./... 和 go vet -tags with_utls ./... 通过。宿主 C 配置、隧道、Java policy、规则订阅检查、Go→native policy contract、IPv4/v6 TCP/UDP/拒绝原有回环均通过。JNI CheckBridge 与修正后 CheckPreflight（预检、Explain、Unicode、无 TUN 等）通过。修正后重新构建宿主 Go shared library，TestTunnelToVision 两轮真实 HEV 合成 TUN 回环通过，覆盖 DNS TCP/UDP、拒绝、双栈 FakeIP、Vision、UDP443 拒绝、TCP443 回退、XUDP、端口/网络条件和 native Direct。
- git diff --check 通过。未触手机、真实节点、原网关、旧 AAR/GeoSite/成熟协议库，不提交/推送。
- **Android AAR 尚未重建**。使用 GOPROXY=off、GOSUMDB=off 的 Android arm64 依赖检查失败，当前模块缓存缺 florianl/go-nfqueue/v2、sagernet/netlink、mdlayher/netlink、sagernet/nftables、godbus/dbus/v5 等传递依赖。须恢复已有公开 Go 模块缓存或获准下载锁定的依赖后，才能四 ABI 构建、校验新符号并更新本地 direct-engine.aar。现存 AAR 和手机安装包仍是 P0-A，不能当 P0-B 真机版本。

## Android 打包补充（22:55–22:56）
- 用户要求直接解决依赖问题；下载已锁定现有公开 Go 模块后，Android arm64 依赖解析通过。未改 go.mod/go.sum 或依赖版本。随后以 GOPROXY=off、GOSUMDB=off 构建四 ABI。
- `direct-engine.aar` SHA-256 `f934f348394c5a2d930e01651c62952d94aa64a6a4170f251957388fcbbf305c`；四 ABI 均检查 DCEPreflight、DCEExplain、原有入口和 LOAD 对齐，压缩完整性、Java 两种 overload 通过。本地替换 `V2rayNG/app/libs/direct-engine.aar`，旧 P0-A AAR 保留备份。
- 独立 Android `./gradlew --offline --no-daemon --console=plain -PDIRECT_CORE_TEST_BUILD=true -PABI_FILTERS=arm64-v8a :app:testPlaystoreDebugUnitTest :app:assemblePlaystoreDebug` 成功（15 秒），60 套/327 项 JVM 单测、0 失败/错误/跳过。APK SHA-256 `97f7fba1f1386d140978256532a0289023acd5f730dbb22fecaa70f4e195870d`，包名 com.v2ray.ang.directtest，APK 中两新库与本次 AAR 逐字节一致。
- 本次未安装手机；P0-B 预检/Explain 在宿主 JNI 已验证，产品 UI 接入仍属 P0-C。未提交、未推送。
