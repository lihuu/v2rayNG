# GeoSite 官方二进制源与 App 独立规则界面验收（2026-12-20 深夜）

状态说明：已在当前工作树 `codex/direct-core` 落地真实官方源解析、独立缓存/回滚、规则引用提取与 App 手动更新/版本显示/持久化/预检接线，并完成本页列出的离线与宿主测试。**未操作手机、未连接真实节点、未提交/推送、未改变旧 App 路径、未删除旧 Xray/旧 dat/成熟协议库。** 未执行或未验证的项目列在最后一节，不宣称完成。

## 1. 真实官方来源核验（临时文件，不打包）

- 官方仓库：`Loyalsoldier/v2ray-rules-dat`，与本地 `AppConfig.GEO_FILES_SOURCES` 首项及 v2rayNG 官方说明一致；替代此前被否决的 MetaCubeX 默认源。MetaCubeX 专用格式、默认方法及相关分支已从 `GeoSiteCatalog` 精准移除，未回退 GeoSite 第一阶段严格文本缓存/代码。
- 运行时规则源（自动跟随新发布，不发 App）：
  - `https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat`
  - `https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat.sha256sum`
- 本次实际核验的固定发布：
  - release tag：`202612192203`，published `2026-12-19T22:03:55Z`
  - 固定地址：`https://github.com/Loyalsoldier/v2ray-rules-dat/releases/download/202612192203/geosite.dat`
  - `geosite.dat` 大小：`11860592` bytes
  - `geosite.dat` SHA-256：`5432e15b638ea2a1166afe87ffe14deacec2ad221871a1a1aab2594da56bf28b`
  - 官方 `.sha256sum` 资产内容为 `5432e15b638ea2a1166afe87ffe14deacec2ad221871a1a1aab2594da56bf28b  geosite.dat`；GitHub API asset digest：`sha256:487148793f264a3469e34792d91944d270e9a8a74c46fdc177bfe01e99d9efdb`
- 数据下载到 `/tmp/loyalsoldier_geosite.dat` 做解析与统计，未复制进仓库/APK/AAR，未写入任何凭据或令牌。代码常量同时记录已验证 tag/SHA/大小用于回归；默认源仍使用 `releases/latest/download/...`，发布日手动更新即可取新规则而不发 App。

### 真实源数据实证

对固定 release 的 `geosite.dat` 完整 protobuf 校验/统计：

- 分类数：`1569`，域名条目：`548045`
- Domain.Type：RootDomain（后缀）`541630`、Full（精确）`6049`、Regex `366`、Plain（关键词）`0`；无未知类型
- 属性：仅 bool 值，键为 `cn`/`ads`/`telemetry`/`!cn`；无 int 属性样本（解析器仍支持 bool/int typed value，拒绝缺失或冲突 typed value）
- 大型分类实测（提取后规范文本）：
  - `CN`：`108260` 条，`2876870` bytes
  - `GEOLOCATION-!CN`：`26869` 条，`767475` bytes
  - `CATEGORY-ADS-ALL`：`216795` 条，`7588436` bytes
  - 全部 1569 分类展开合计 `16638572` bytes；因此不整体展开，不放入 JNI JSON
- 属性过滤实测：`google` 970 条，`google@cn` 126 条，`google@!cn` 7 条；未知属性 `google@missing` 明确拒绝。

## 2. 实现内容

### 2.1 独立有界 protobuf 解析与缓存（`direct-core/native/android/com/v2ray/ang/directcore/GeoSiteCatalog.java`）

- 自实现 v2fly `routercommon/common.proto` 的 `GeoSiteList`/`GeoSite`/`Domain`/`Attribute` 有界解码，**未引入 protobuf runtime 或 Xray/v2ray runtime**。
- 类型精确映射：`Plain(0)`→`DOMAIN-KEYWORD`，`Regex(1)`→`DOMAIN-REGEX`，`RootDomain(2)`→`DOMAIN-SUFFIX`，`Full(3)`→`DOMAIN`；拒绝未知枚举、未知字段/线型、无效域名/关键词/正则/UTF-8、重复分类/属性、截断/超限。
- 属性选择语义按 v2ray：`@` 后多个属性键大小写不敏感、全部存在（AND）、仅按属性键存在匹配；支持 `!cn`；空属性、未知属性、无命中条目均明确拒绝。
- 保留规则文本原始 `GEOSITE,<category>@attr,<policy>` 写法；分类键规范化为 Go 使用的 `geosite:<小写 token>`，缓存中保留原始分类名（如 `GOOGLE`）。
- 独立二进制下载通路：仅 HTTPS/官方 `github.com` 与 `release-assets.githubusercontent.com` 重定向；连接/读取/总超时；最多 5 次重定向；拒绝 HTML、非法 .sha256sum、摘要不匹配、超限；`DatFileStore` 内容寻址 blob + 原子状态文件；保留当前/上一版；失败保持旧版；`rollbackDat` 原子回滚；首次无缓存明确拒绝。**未改动 `RuleSubscriptions` 的文本下载上限。**
- 内存/提取边界：dat 上限 64 MiB、分类上限 4096、总条目 2,000,000、单分类 500,000；单次引用提取上限 300000 条/16 MiB。

### 2.2 Go 规则与预检接线

- 新增可选 `ruleSetFiles`（规则集 ID→`{path,sha256}`）：Go 在预检/启动读取本地文件，校验大小、SHA-256、UTF-8 后并入既有 `ruleSets`，继续使用同一 Go parser/preflight/Explain，不增加第二套路由语义；配置文件/路径错误不泄漏规则正文。JNI 配置 JSON 仅包含路径和摘要，保持 1 MiB 上限不变。
- 只对 `geosite:` 集合/文件把单集合及展开上限有界放宽到 300000，以覆盖实测 CN/CHINA-LIST/CATEGORY-ADS-ALL；普通顶层规则和普通文本集合仍为 100000，`RuleSubscriptions` 仍为 4 MiB。
- `GEOSITE` 保留 `@attr` token（如 `GEOSITE,google@cn,...`），通过同一规则集键和来源 ID 定位；`ruleSetFiles` 与 `ruleSets` 冲突、缺失文件、摘要不匹配、目录、空文件、非法 UTF-8、超限均失败关闭。

### 2.3 Android 独立规则界面与快照

- `DirectCoreGeoSite.kt`：从规则文本提取 GEOSITE 引用（不解析/路由规则）；`DirectCoreGeoSiteService` 调用官方二进制源，按引用分类提取到内容寻址不可变规则文件；`AndroidDirectCoreGeoSiteProvider` 使用 App 独立目录 `files/direct-core/geosite`。
- `DirectCoreRuleSnapshot` 新增持久化 `geositeRefs`（token/原始分类/版本/原 dat SHA/正文 SHA/条数），与规则绑定一起存 MMKV；无节点凭据。已有待启用/最后成功/活动快照固定旧引用；更新数据不会热变活动规则，下一次预检才生成新引用。引用文件缺失或损坏在预检/启动前明确阻止，不回退当前源。
- `DirectCoreRuleEditor`（仅独立 directtest 包）新增官方源说明、当前/上一版本与 SHA 前 12 位/缓存时间显示、手动更新、回滚上一版按钮；更新在 IO 线程执行，先校验完整 dat、`.sha256sum` 及当前规则引用的分类，失败保留旧缓存。规则文本区保留 `GEOSITE,google@cn,...` / `GEOSITE,google@!cn,...` 写法提示；预检统计继续显示 `geosite:...` 集合。
- `DirectCoreProfileMapper` 在配置中输出 `ruleSetFiles`；预检/Explain/激活使用同一引用与摘要校验路径。

## 3. 本次执行的测试与结果

- `GOPROXY=off GOSUMDB=off go test -race -tags with_utls -count=1 ./...`（`direct-core/engine`）：通过（bridge/route/outbound）。
- `GOPROXY=off GOSUMDB=off go vet -tags with_utls ./...`：通过。
- Java 宿主（JDK 21，`--release 11`）：
  - `CheckSubscriptions` 通过（既有文本订阅行为未改）。
  - `CheckGeoSite <text fixture...>` 通过；并附加真实 `/tmp/loyalsoldier_geosite.dat` 参数运行真实源解析/属性/规模断言通过（`java geosite real-source checks passed`）。
  - 新增覆盖：严格类型/属性语义、未知类型/字段/属性拒绝、int/false 属性编码、官方 latest 重定向→固定 tag→asset 主机链、tag/SHA 元数据、摘要不匹配/HTML/畸形校验和/网络失败/validator 失败/状态或 blob 写失败均保旧、禁止重定向主机、重定向循环、大小上限、二次更新保留上一版、回滚、首次空缓存拒绝、损坏状态/blob、文件 store 原子替换、不可变规则文件缺失/损坏/写失败/超限、JNI 配置 JSON 不含正文。
- `WITH_ENGINE=1 bash direct-core/checks/check.sh`（JDK 21、HEV 只读树、offline Go）：通过，含 CheckSubscriptions、CheckGeoSite、Go→native policy contract、IPv4/IPv6 TCP/UDP/拒绝、JNI 自排除、JNI CheckPreflight/Explain、合成 TUN `TestTunnelToVision`。
- `bash direct-core/native/scripts/run-host-tests.sh`（JDK 21、HEV 只读树）：通过（config/tunnel/java policy/host tests）。
- Gradle（`--offline --no-daemon`，JDK 21，SDK）：
  - 普通 JVM：`:app:testPlaystoreDebugUnitTest` 通过，61 套/348 项，0 失败/0 错误/0 跳过。
  - 独立测试版 JVM：`-PDIRECT_CORE_TEST_BUILD=true :app:testPlaystoreDebugUnitTest` 通过，61 套/348 项，0 失败/0 错误/0 跳过（新增 GeoSite 引用提取/快照持久化/`ruleSetFiles` 配置/首次空缓存/不可变文件损坏测试）。
  - `-PDIRECT_CORE_TEST_BUILD=true -PABI_FILTERS=arm64-v8a :app:assemblePlaystoreDebug` 通过。
- 四 ABI AAR 重建并核验：`direct-engine.aar` SHA-256 `c3ff499863d6f2a06c87d8f93b1c5b364c7b4d9913cd0100f85b097b3a455a2b`；`javap` 确认包含新 `DatSource`/`DatFileStore`/`GeoSiteDat`/`refreshDat`/`rollbackDat`/`materializeRuleSet` 等类与方法；四个 ABI 的 `libdcengine.so`/`libdirectcore.so` 符号与 16 KiB 对齐检查通过。旧 AAR SHA-256 `f934f348394c5a2d930e01651c62952d94aa64a6a4170f251957388fcbbf305c`，备份在 `V2rayNG/app/libs/direct-engine.aar.pre-geosite-backup-20261220235536`。
- arm64 APK：`V2rayNG/app/build/outputs/apk/playstore/debug/v2rayNG_2.4.7-directtest_arm64-v8a.apk`，SHA-256 `2d2920c952701212d3a86625e54daefaab7bea2e77179a8c5006f69ea549aab4`；包内 `libdcengine.so`/`libdirectcore.so` 与本次 AAR 中 arm64 文件 SHA-256 一致（`c93a4...`/`4f4ec...`）。`git diff --check` 通过。

## 4. 未验证与剩余事项

- **GeoIP 尚未实现**：同 Loyalsoldier/v2ray-rules-dat 官方二进制源的设计相同，但按任务取舍先交付 GeoSite；`GEOIP` 当前仍只接受既有 CIDR 正文，不支持读取 `geoip.dat`，后续单独实现并验证类型/大小/属性差异。
- **未做真机/模拟器/真实节点验收**：没有操作手机、没有安装 APK、没有实际启动独立 VPN、没有在 Android 上点击手动更新下载 11.8 MiB 真实源、没有验证设备上版本显示/预检命中/重启后快照固定/回滚。真实源通过 curl 下载到临时文件并由宿主 Java 解析断言；下载器官方重定向/超时/失败保旧由模拟连接测试覆盖，尚未在设备网络下实测。
- 没有定时后台自动刷新；当前“发布日自动更新而不发 App”通过手动更新访问 `releases/latest/download/...` 实现，App 不会在后台静默联网更新规则。
- 未改变旧 App/旧路由/旧 Xray 路径；旧 `libgojni.so`、HEV 旧库和旧 dat 仍保留，P0-D 物理剥离及其门槛未执行。APK 中仍可见旧的合法本地库属于保留项，不代表本次验证了旧路径。
- 一个配置同时引用大量 `geosite:` 分类仍受 300000 展开规则/32 MiB 集合总边界限制，超限会明确拒绝而不是静默截断；未来若需更大全集需另行评估内存/启动成本。
- 未提交、未推送；所有改动仅在当前工作树，未新建工作树。
