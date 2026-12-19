# 交给下一位开发 Agent · Android 自用代理

你负责直接实现、测试、构建和交付。先完成一次官方上游同步，锁定可构建的分叉点，再在这个节点上整合我的 Emerald Minimal 设计、已有分流实现与[功能路线图](android-function-roadmap.md)。这是个人自用项目，Android 免 Root，保留 Xray，一加 13T 是主要验收设备。我已经试用并认可新 UI，不要重新做设计选型或再出设计稿。先检查现场，简要报告所选基线，随后直接动手，不要停在分析或等我逐项确认。

## 1. 找齐四份成果

项目根目录是 `/Users/lihu/git/v2rayNG`。以下是交接时的本地快照。先读各自适用的 AGENTS.md、分支状态和用户后续提交。若有更新，保留已有工作，记录实际采用的 SHA。以下相互独立的分支都属于同一个本地 Git 仓库，不能假定另一台机器只克隆 origin 就能拿齐。

| 用途 | 分支与提交 | 应该拿走的内容 |
| --- | --- | --- |
| 我认可的设计 | `master`，交接时与 `origin/master` 同在 `960025cf`，基于 2.1.8 | `cedbb4b2` 实现 Emerald Minimal，`960025cf` 锁定 DESIGN.md、设计变量和对比度。实际 Android 布局、资源、交互与 DESIGN.md 一起作为验收依据 |
| 上午第一版功能与基准 | `codex/android-shared-rules`，`a032df82` | `23f1d843` 规则订阅、本机出口绑定和旧说明 `docs/personal-android.md`；`0f7d6a82` 域名匹配、节点链、出口校验及测试；`a032df82` 的 `bench/power/` 是可复用的功耗工具 |
| 上午新版功能 | `codex/android-policy-247`，`cc783d9e` | 父基线 `c149b06c` 是官方 2.4.7。优先取 `ae46ec96` 相对该基线的业务逻辑、测试及独立测试包配置。`cc783d9e` 是后来尝试的另一套 Material 界面，只参考行为，视觉方案已放弃 |
| 新需求与验收 | `codex/android-function-roadmap` | `38ff0773:docs/android-function-roadmap.md` 含 16 项验收任务。把路线图纳入集成分支，按实际证据更新。旧说明与之冲突时采用本次交接及新路线图 |

本地工作树分别为项目根、`/Users/lihu/.codex/worktrees/ng-rules/v2rayNG`、项目下 `.worktrees/codex-android-policy-247` 和 `.worktrees/codex-android-function-roadmap`。这些只作为来源，不覆盖、不清理。实际采用的 UI 如有未提交改动，先核对并单独保全。没有本地引用时先检查对象是否存在，缺失就说明所缺提交，不要自行用原版替代。

## 2. 先同步，再锁定分叉点

`origin` 是我的 fork（lihuu/v2rayNG），`upstream` 是官方（2dust/v2rayNG）。交接时本地 `upstream/master` 指向 `c149b06c`，这是历史快照。执行时重新核对官方默认分支和最新提交。下面是从这台 Mac 开始的命令，远程地址或默认分支发生变化时先核对再调整。

```bash
R=/Users/lihu/git/v2rayNG
git -C "$R" status -sb
git -C "$R" worktree list
git -C "$R" branch -avv
git -C "$R" remote get-url origin
git -C "$R" remote get-url upstream
git -C "$R" fetch --no-recurse-submodules origin master
git -C "$R" ls-remote --symref upstream HEAD
git -C "$R" fetch --no-recurse-submodules upstream master
BASE=$(git -C "$R" rev-parse 'upstream/master^{commit}')
git -C "$R" log -1 --format='%H %cs %s' "$BASE"
git -C "$R" rev-list --left-right --count "master...$BASE"
git -C "$R" show 960025cf:DESIGN.md
git -C "$R" show 38ff0773:docs/android-function-roadmap.md
git -C "$R" diff --stat 9439c332 960025cf
git -C "$R" diff --stat c149b06c ae46ec96
git -C "$R" show --stat a032df82
```

1. 优先选刚获取的官方默认分支 HEAD。新建独立集成工作树，例如 `git -C "$R" worktree add --no-track -b codex/android-personal-fork "$R/.worktrees/codex-android-personal-fork" "$BASE"`。若该任务已在进行，先核实已有工作树的基线与改动后继续。不要在有新 UI 的 master 上直接 pull、reset 或强推。
2. 先在干净上游跑基线构建和测试，记录完整 SHA、版本、依赖、测试结果和已有失败。依据该提交的 `.github/workflows/build.yml`、Gradle wrapper、子模块 gitlink 准备 Xray AAR 和 HEV。若最新提交存在实质阻塞，先排除环境问题，再选最接近的可构建官方版本，记录差异和理由。不得默默沿用旧 2.1.8。
3. 将选定 SHA、依赖版本、日期、复现命令及基线失败项写入集成分支的分叉记录。至此完成一次性同步。**此后默认独立演进，停止常规上游合并，不自动 rebase，不配置自动同步。** 后续主要关注与本项目相关的安全修复，评估影响和依赖后按需挑选最小补丁，保留来源提交、回归测试及回退说明。功能更新另行决定。
4. 集成分支是候选新主线。保留原 master 和全部参考分支。未获授权不切换默认分支、不合并、不推送、不发布。这里的“同步”指先在本地基于官方代码建立可复现的开发起点。

## 3. 整合步骤

**先保住我的成品体验。** 2.1.8 的 Emerald Minimal 使用 XML/View，2.4.7 手机端已迁到 Compose。先检查最新上游实际框架，在新基线上按原设计等效移植，用运行效果验收。保留“连接、节点、订阅、设置”四个入口、连接按钮三态、地区徽标、节点单一更多菜单、配色、间距和深浅色。重点查 `OrbitalConnectButtonView`、`RegionBadgeHelper`、主页面、节点、订阅、路由、设置和协议编辑页。新功能沿用这些规范。避免整分支覆盖、照搬上午首页、恢复抽屉或用截图占位。

**再移植分流。** 对比最新上游与 `ae46ec96`，先复用已有能力，按功能提取差异，避免把两套实现重复叠加。关键路径在 `V2rayNG/app/src/main/java/com/v2ray/ang/` 下。查 `core/CoreConfigContextBuilder`、`CoreConfigManager`、`CoreProxyChainSupport`、`CoreRoutingRuleMapper`，以及 `handler/RuleSubscription*`、`MmkvManager`、`SettingsManager`、对应实体和 ViewModel。同步迁移五组测试，覆盖链方向、规则映射、域名输入、订阅解析和刷新回滚。新增测试覆盖上游变化及既有配置升级。分层提交，方便单独回退。

**本轮直接完成路线图 P0。** 按以下顺序形成可运行版本。遇到个别真机条件缺失时，先完成其他独立工作。

- 同一应用按域名分流，按启用规则顺序首次命中。精确匹配、后缀边界、手写例外、策略组和拦截都要可用。未知域名或无法识别的真实 IP 默认代理。完整 JSON 保留独立使用能力，说明何时使用本机规则。
- A 组走机场首跳再到 ISP 落地，B 组只走机场单跳。检查 A 的 `dialerProxy` 方向、B 不继承链、策略组正确转换为 `balancerTag`。只有显式 DIRECT 才走本机直连。重名、缺失、失效、更新失败时明确提示，保留上次有效配置，禁止悄悄换出口或缩短链。
- 规则集和节点订阅独立。HTTPS 手动刷新，先支持 Shadowrocket 的 DOMAIN 与 DOMAIN-SUFFIX。本机绑定优先，第三列远端策略不覆盖本机出口。与 DAE 复用同一域名源并对照样例，不承诺任意格式互转。刷新保持顺序、启停、锁定和出口，空结果或失败回滚，不写出订阅令牌。
- 能预览域名命中原因，另查实际连接的规则、出口链和失败原因。默认脱敏，详细诊断按需开启并自动结束。检查 URL 路径内的令牌，不只去掉查询参数。
- 用同一浏览器验证 A、B、DIRECT、BLOCK、默认代理五种结果，另换应用复测。用请求编号、目标端来源、首跳记录和 TUN 计数交叉确认。不能用一次启动成功代替分流实测。没有合适节点时使用测试配置完成可做的部分，不读取私人凭据，明确剩余条件。

## 4. 构建、设备和后续工作

- 既往成功环境为 JDK 21、SDK 37.1、arm64-v8a。官方 2.4.7 当时匹配 AndroidLibXrayLite `v26.12.11`，HEV `74a76b9e`，本机用 NDK `27.0.12077973` 覆盖构建。新基线必须复核，不照抄版本。历史命令为在 `V2rayNG/` 下执行 `bash gradlew -PABI_FILTERS=arm64-v8a -PNDK_VERSION=27.0.12077973 :app:assembleFdroidDebug :app:testFdroidDebugUnitTest`。遵守实际基线的测试要求，记录新增与继承失败。
- 上午 2.4.7 试验版 258 项单测通过，一加 13T 上安装、冷启动成功。旧 2.1.8 曾有 UtilsTest 两项失败。这些仅作历史对照。先确认当前试用包、签名、版本和数据归属。上午测试包为 `com.v2ray.ang.fdroid.policytest`，桌面名“分流 NG”。不同包名数据不共享。保留用户当前试用版和配置，不卸载、不清数据、不覆盖两个原版。确认同包、同签名且可升级才原地更新独立测试版。
- 无线 ADB 先查 `adb -P 5041 devices -l`。以前默认服务列表为空但独立服务可用。必要时用 Bonjour 的 `_adb-tls-connect._tcp` 查已配对一加，解析本次端口后重连，不硬编码旧端口。只有确实需要解锁或系统授权才找我，不要反复询问无线调试是否开启。
- P1 保留 FakeDNS，评估选择性 FakeIP、故障切换与功耗。取回 `a032df82:bench/power/`，按实际应用指定 `--proxy-package`。此前只测得三轮关闭 VPN 的 45 MiB 负载，电量分别下降 4、1、2 mAh。完整 ABBA + AA 和待机测试未完成，无法宣称省电。避免新增常驻探测或轮询。
- P2 系统级绕过默认关闭。Xray DIRECT 仍可能经过 TUN。Android 17 固定地址排除与恢复的 Demo 曾等待 2 秒后通过 5 轮，不能据此认定按域名动态排除安全。共享 IP、TTL、切网、首包和撤销均需另验。本轮不接 Tailscale、MITM、Root/eBPF，不改家庭网关。
- 交付时请给出上游分叉 SHA、工作树和提交、保留的新 UI 与功能差异、可安装 APK 和哈希、单测与真机证据、未验项和回退办法。按证据勾选路线图，区分已实现、已编译、已安装、已确认实际出口。直接交付可试用版本。
