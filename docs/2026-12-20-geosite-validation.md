# GeoSite 独立文本源与缓存第一阶段验收（2026-12-20）

## 范围与结论

- 分支：`codex/direct-core`，工作树 `/Users/lihu/git/v2rayNG/.worktrees/codex-direct-core`。保留全部已有 P0-A/B/C 未提交改动与 docs；未新建 worktree、未提交/推送、未改原分支和原 App、未连接/安装/启动手机、未改旧 Xray/dat/协议库/旧构建流程。
- 本阶段只落地 GeoSite 独立分类文本源与本地缓存的第一段：严格文本源转换、格式/版本/摘要/大小/UTF-8/非空校验、复用 `RuleSubscriptions` 下载、原子候选与最近成功/上一版缓存、失败保旧、首次无有效缓存拒绝引用。
- **未接入 Android App 的快照/UI/自动刷新流程**，本阶段没有 Android Kotlin/Gradle 改动，因此未运行 Gradle；P0-C UI 节点选择未改（尚无必须修改的兼容提示）。
- **未选定或宣称验证任何真实公开 GeoSite 下载 URL**。模块只接受调用方显式配置的固定 HTTPS `Source`（稳定分类 ID、格式、版本、URL、SHA-256、大小上限）；测试使用保留域名 `fixture.invalid` 模拟连接与离线 fixture，不访问公网，不把旧 `geosite.dat` 当文本，不改变旧配置。

## 采用的文本格式

格式标识 `v2fly-domain-list-community-text-v1`：V2Fly domain-list-community 纯文本的严格子集。

- 接受整行 `#` 注释、空行、UTF-8 BOM（仅开头）、LF/CRLF。
- 行语法：`domain:example.com` 或裸域名 -> 后缀；`full:www.example.com` -> 精确；`keyword:tracker` -> 关键词；`regexp:^...$` -> 正则。大小写/尾点/标签规则沿用现有 Go `normalizeDomain`/`normalizeKeyword` 语义并在 Java 转换层保持一致。
- 转换输出为现有 Go parser 已支持的规范行：`DOMAIN,` / `DOMAIN-SUFFIX,` / `DOMAIN-KEYWORD,` / `DOMAIN-REGEX,`，写入 `ruleSets["geosite:<小写分类 ID>"]`；用户规则保留 `GEOSITE,<分类>,<策略>` 名称与稳定 ID，由现有 Go `ruleSets` / parser / preflight / Explain 做唯一路由和校验，不新增第二套解析器或路由器。
- 明确拒绝并带来源行号（不打印域/正文/URL/令牌）：`include:`、`@` 属性、`!` 排除、`attr:`/`attribute:`、`cidr:`/CIDR/IP 字面量、未知前缀、通配符、畸形/空白/控制字符、空有效条目、无效 UTF-8、超限和摘要不匹配。
- 正则不在 Java 中按另一套引擎编译；最终由现有 Go RE2 parser/preflight 验证（提交缓存前必须通过调用方 `CandidateValidator`）。

## 实现要点

- 新增 `direct-core/native/android/com/v2ray/ang/directcore/GeoSiteCatalog.java`：
  - `Source`、`Entry`、`State`、`ResolvedRuleSet`；`FileStore` 通过临时文件 + 原子 rename（不支持时回退 replace）写缓存，失败清理临时文件并保留旧文件。
  - 复用 `RuleSubscriptions.refresh` 的 HTTPS 限制、超时、非重定向、UTF-8/HTML/限额检查；下载后校验来源元数据、原始字节 SHA-256、单源大小、非空条目并转换。
  - 刷新要求非空 `CandidateValidator` 验证完整候选 `ruleSets`（可接现有 Go preflight），验证全部通过后才写缓存。任何下载/格式/摘要/验证/落盘失败都抛错并保持调用方 `State` 与持久化旧内容不变。
  - 缓存以 `GEOSITE-CACHE-V1` 严格文本编码保存 raw 源的 SHA-256、source URL 的不可逆摘要（不落 URL 令牌）、转换后正文 SHA-256、保存时间和规范正文；解码拒绝损坏、重复、二进制旧 dat 样数据和篡改正文。
  - `resolve` / `materializeRuleSets` 只有缓存条目的格式、版本、URL 摘要、原始摘要全部匹配当前 `Source` 且正文校验通过才返回；首次无缓存、损坏或来源变更未刷新成功时拒绝引用。`rollback` 可将上一版同来源/匹配来源条目原子提升为当前。
- 新增 `direct-core/checks/CheckGeoSite.java`：宿主可运行的离线检查，使用模拟 `RuleSubscriptions` 连接和临时文件/内存存储，不访问网络。
- 离线 fixture：`direct-core/checks/fixtures/geosite-google.source.txt`（SHA-256 `8ab6bd779c6a15cc4cfabf237585f0a5f396a273b3c86fb002c15676c8b52bf4`）与期望规范输出 `geosite-google.rule-set.txt`（SHA-256 `1b99c24af1f640768a3030f1f4684051236e20638985bf820c78a6682b5ba5db`）。
- Go 侧只新增 `direct-core/engine/route/geosite_test.go`，读取同一规范 fixture 验证现有 `GEOSITE` / `ruleSets` / preflight / Explain 集成，没有改路由生产代码。
- `direct-core/checks/check.sh` 仅在 `WITH_ENGINE=1` 的 Java 检查部分增加编译 `GeoSiteCatalog` / `CheckGeoSite` 并运行 fixture 检查。

## 本阶段改动文件

新增：

- `direct-core/native/android/com/v2ray/ang/directcore/GeoSiteCatalog.java`
- `direct-core/checks/CheckGeoSite.java`
- `direct-core/checks/fixtures/geosite-google.source.txt`
- `direct-core/checks/fixtures/geosite-google.rule-set.txt`
- `direct-core/engine/route/geosite_test.go`
- `docs/2026-12-20-geosite-validation.md`

修改：

- `direct-core/checks/check.sh`（仅追加 GeoSite Java 编译/运行）
- `direct-core/README.md`（GeoSite 第一阶段说明）
- `direct-core/engine/route/README.md`（`GEOSITE` 文本源与拒绝边界说明）

未改动任何 `V2rayNG/app` Kotlin/Java/Gradle/Manifest/资源文件；既有 P0-A/B/C 工作树改动保持原样。

## 测试与结果

全部通过（离线，无真实节点/公网请求）：

1. Java 独立编译/检查（Java 11 目标）：
   ```sh
   javac --release 11 -d "$tmp" \
     direct-core/native/android/com/v2ray/ang/directcore/{RuleSubscriptions,GeoSiteCatalog}.java \
     direct-core/checks/{CheckSubscriptions,CheckGeoSite}.java
   java -cp "$tmp" com.v2ray.ang.directcore.CheckSubscriptions
   java -cp "$tmp" com.v2ray.ang.directcore.CheckGeoSite \
     direct-core/checks/fixtures/geosite-google.source.txt \
     direct-core/checks/fixtures/geosite-google.rule-set.txt
   ```
   结果：`java subscription tests passed`、`java geosite catalog tests passed`。

2. Go 全量 race/vet：
   ```sh
   cd direct-core/engine
   GOPROXY=off GOSUMDB=off go test -race -tags with_utls -count=1 ./...
   GOPROXY=off GOSUMDB=off go vet -tags with_utls ./...
   ```
   结果：`bridge`、`outbound`、`route` 全部通过；`vet` 无输出/通过。

3. 现有完整宿主检查（读入已初始化到 74a76b9 的 HEV 只读工作树）：
   ```sh
   WITH_ENGINE=1 HEV_SRC=/Users/lihu/git/v2rayNG/.worktrees/codex-android-policy-247/hev-socks5-tunnel \
     bash direct-core/checks/check.sh
   ```
   结果：订阅测试、GeoSite 检查、Go→native policy contract、IPv4/IPv6 TCP/UDP/拒绝回环、JNI 自排除、JNI preflight/explain、合成 TUN `TestTunnelToVision` 均通过。

4. `git diff --check` 通过。

测试覆盖重点：

- 精确/后缀/关键词/正则匹配语义与边界误命中：`notgoogle.com`、`google.com.evil`、`sub.signin.gstatic.com`（精确不吞子域）、`cdn12.example.org` 命中而 `cdnX.example.org` / `cdn12.example.org.evil` / `cdn12a.example.org` 不命中；预览/Explain 来源为 `geosite:google`、顶层行和集合行定位正确，策略别名保持。
- 源格式拒绝：include、`@` 属性、`!` 排除、CIDR/IP、未知前缀、通配符、畸形行、仅注释空集、非法 UTF-8、超限、摘要不匹配、非法类别/版本/格式/URL/大小上限。
- 缓存/故障：首次无缓存引用失败；离线失败保旧；下载无效 UTF-8/HTML/摘要不匹配/validator 拒绝/落盘失败均保旧；二次成功将旧当前移入上一版；回滚原子切换上一版；来源 URL 变更离线拒绝引用、刷新失败保旧、成功后新来源生效；其它分类刷新保留；损坏缓存/篡改正文摘要/二进制旧 dat 样内容拒绝；`FileStore` 原子覆盖与目录目标失败保旧。
- 集成：规范 GeoSite 正文经现有 Go `ruleSets` + `GEOSITE` + preflight/Explain 校验，不完整/非法正文/旧 dat 样字节被现有 parser/preflight 拒绝。

## 尚未完成 / 未验证

- 没有验证任何真实公开仓库、下载链接、提交/发布版本或实际 GeoSite 分类内容；未选定正式来源清单，未实现 App 内的来源配置界面或自动/手动刷新 UI。
- 未把 `GeoSiteCatalog` 接入 `DirectCoreRulesRepository`/MMKV 快照、服务激活事务或 Android 文件目录持久化；当前是可独立宿主验证的模块 + 离线 fixture。
- 未做 Android Gradle 构建/单测（本阶段无 `V2rayNG/app` 改动）。
- 未验证跨进程真实文件系统持久化、Android 存储权限、后台刷新调度、规则集位置/启停/锁定与其它订阅的产品级合并（属后续 P1 集成）。
- 未做真机、真实节点、旧 dat 与文本分类的全量等价对照、性能/耗电或 P0-D 物理剥离。
