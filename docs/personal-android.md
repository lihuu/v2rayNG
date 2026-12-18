# 个人 Android 客户端交接文档

> 基线：当前独立工作区 `v2rayNG`，版本 `2.1.8`（`versionCode = 728`），基线提交 `e8a42013`。
> 本文档只描述个人客户端的目标、当前能力证据、分期和验收；不包含任何生产订阅地址、个人域名或凭据。

## 1. 产品目标

目标体验对齐 DAE / Shadowrocket 的“统一规则”模型，但保持个人 Android 客户端定位：

- **规则不按应用筛选**。规则只识别流量（域名、IP、端口、协议等），出站由本机规则独立绑定，不依赖“按应用分流”。
- **节点订阅与分流规则订阅分离**。保留现有上游节点订阅能力；规则订阅独立添加、刷新和绑定本机出口，不改变节点订阅流程。
- **规则优先级固定且可读**：
  1. 拦截（block）
  2. 手写例外 / 指定出口
  3. 直连（direct）
  4. 默认代理（proxy）
  5. 未知流量默认代理
- **同一应用不同域名可走不同出口**，因为规则只看流量，不看包名。
- **按域名绑定不同节点或策略组**；后续 X 类入口可绑定本机 ISP 策略。
- **未来支持 JMS 首跳 + 固定 ISP 末跳**。
- **缺失出口必须明确报错**，不允许静默回退到默认代理。
- **规则订阅刷新安全性**：失败、空结果、仅含不支持项时保留上次有效版本；不修改其他规则、保持顺序、保留用户出口选择；不在日志中输出订阅 URL 中的凭据，也不把订阅元数据导出到无关规则导出内容。
- **保留 FakeDNS**。FakeDNS 是核心内 DNS 拦截/映射机制，与 Android 系统 VPN 的按应用绕过（`VpnService` / per-app bypass）不是一回事：前者影响 DNS 解析与嗅探还原，后者是系统层决定哪些应用流量进入 VPN。个人客户端继续保留现有 FakeDNS 开关与配置路径。

## 2. 当前版本能力证据

以下均基于当前工作区代码检查，可直接交接复核：

| 能力 | 当前证据 | 说明 |
| --- | --- | --- |
| 上游节点订阅 | `V2rayNG/app/src/main/java/com/v2ray/ang/ui/SubSettingActivity.kt`、`SubEditActivity.kt`、`handler/SubscriptionUpdater.kt`、`handler/MmkvManager.kt`（`SUB` 存储） | 节点订阅独立存在，后续规则订阅不替换、不改写上游节点订阅。 |
| 可排序路由规则 | `ui/RoutingSettingActivity.kt`、`ui/RoutingSettingRecyclerAdapter.kt`、`ui/RoutingEditActivity.kt`、`viewmodel/RoutingSettingsViewModel.kt`、`handler/MmkvManager.kt`（`pref_routing_ruleset`） | 规则列表可拖拽排序、启停、编辑；新规则订阅会写入同一列表以复用排序和开关。 |
| 核心配置路由生成 | `core/CoreConfigManager.kt`：`getRouting()`、`getRoutingUserRule()`、`injectCustomOutbounds()`；`dto/V2rayConfig.kt`：`RoutingBean.RulesBean` | 生成 V2Ray/Xray 配置时按 `RulesetItem` 顺序写入 `routing.rules`；本机自定义出口通过 outbound tag 绑定。 |
| 自定义节点作为出口 | `core/CoreConfigContextBuilder.kt`（`resolveCustomOutbounds()`）、`core/CoreConfigManager.kt`（`injectCustomOutbounds()`）、`core/CoreOutboundBuilder.kt` | 现有规则按 remarks 关联已有节点并注入 outbound。 |
| 策略组 / 自定义出站 | `dto/entities/ProfileItem.kt`（`policyGroupType` / `policyGroupFilter` / `policyGroupSubscriptionId`）、`core/CoreConfigManager.kt`（`buildGroupConfig()` / `getBalance()`） | 当前版本已有策略组配置基础；本次补齐“策略组作为规则本机出口”的注入路径。 |
| 缺少出口的旧行为 | 基线 `CoreConfigManager.getRoutingUserRule()` 中缺失自定义 tag 会回退到 `proxy` | 这是需要纠正的风险点；本次对不可用出口改为显式错误。 |
| FakeDNS | `core/CoreConfigManager.kt`：`getInbounds()`、`getFakeDns()`、`getCustomLocalDns()`；`AppConfig.PREF_FAKE_DNS_ENABLED` | 依赖本地 DNS + FakeDNS 开关，继续保留；与系统按应用绕过无关。 |
| 按应用代理能力 | `ui/PerAppProxyActivity.kt`、`utils/PackageUidResolver.kt` | 属于系统/内核既有能力，不作为本次统一规则的筛选维度。 |
| 现有单测 | `V2rayNG/app/src/test/java/com/v2ray/ang/`：`HttpUtilTest.kt`、`UtilsTest.kt`、`fmt/ShadowsocksFmtTest.kt` | 本次新增规则订阅解析、刷新、配置映射单测。 |

## 3. 本期落地（第一阶段纵向功能）

### 3.1 范围

在现有“路由设置”增加中文/英文入口“规则订阅 / Rule subscriptions”，实现最小可用闭环：

1. 用户添加 HTTPS 规则订阅：名称、URL、本机出口。
2. 手动刷新订阅。
3. 本机出口可选：直连（direct）、默认代理（proxy）、拦截（block）、已有自定义节点或策略组（复用现有 remarks 选择器）。
4. 列表展示：名称、来源（脱敏后的 URL）、规则条数、命中策略/出口。
5. 兼容 Shadowrocket 基础两列文本：
   - `DOMAIN,example.com` → 核心规则 `full:example.com`
   - `DOMAIN-SUFFIX,example.com` → 核心规则 `domain:example.com`
   - 忽略空行、注释和不支持的规则类型；允许第三列策略。
6. 解析结果写入现有 `RulesetItem` 列表，保持可拖拽排序，并进入核心配置 `routing.rules`。
7. 刷新失败、空、全部为不支持项时保留上次有效版本；不触碰其他规则；原地替换以保持顺序；保留用户选择的出口和启停状态。
8. 缺少出口时在规则订阅层和核心配置生成层显式报错，不静默回退。
9. 不在日志输出订阅 URL/凭据；规则导出只包含规则本身，不包含订阅 URL。

### 3.2 明确不做

- 不做全量首页/节点/规则/设置视觉改版。
- 不替换 Xray 内核，不实现 DAE/Shadowrocket 全语法。
- 不自动创建生产订阅，不写入任何默认个人地址或凭据。
- 不做动态绕过默认开关，不把实验能力放进默认路径。
- 不改动上游节点订阅的数据与刷新流程。

### 3.3 验收

- 单元测试覆盖解析、URL 校验/脱敏、添加/刷新/编辑/删除编排、失败保留、顺序和出口选择保留、核心路由映射。
- `assembleDebug` 或可报告的针对性构建/单测路径通过；若本机 AAR/SDK/网络阻塞，记录具体命令、错误与已完成的替代验证。
- 手工烟测（有设备时）：从路由设置进入规则订阅，添加公开 Shadowrocket 测试实例（仅作为公开测试 URL，不写入代码默认值），确认条数、命中策略、路由列表中可排序、核心配置规则顺序正确；断开网络刷新后保留旧条数；删除订阅不影响其他规则。

## 4. 后续分期

### 第二阶段：统一规则模型与优先级

- 统一规则抽象，支持拦截 → 手写例外/指定出口 → 直连 → 默认代理 → 未知默认代理的明确顺序展示与执行。
- 同应用多域名不同出口的端到端验证；规则仅基于流量识别。
- 支持域名绑定不同节点或策略组；完善策略组作为规则出口的可观测性（匹配计数/最近命中）。
- X 类入口绑定本机 ISP 策略的配置模型。
- JMS 首跳 + 固定 ISP 末跳：配置模型、校验和显式失败提示。

### 第三阶段：低功耗、诊断与中文体验

- 低功耗策略与连接复用优化。
- 诊断页：当前订阅、当前出口、规则命中与失败原因，不泄露凭据。
- 现代简洁中文首页 / 节点 / 规则 / 设置，主界面能看懂当前订阅及出口。
- 动态绕过只作为实验开关，不进入默认配置。
- Android 17 空重建过渡约 0.5 秒；等待 2 秒后测试“段排除/恢复”5 轮通过，作为专项验收项记录日志与结果。

## 5. 本次实现与验证记录

### 5.1 新增 / 修改位置

- 入口：`V2rayNG/app/src/main/java/com/v2ray/ang/ui/RoutingSettingActivity.kt`、`res/layout/activity_routing_setting.xml`，新增中英文“规则订阅 / Rule subscriptions”入口与已配置数量摘要。
- 规则订阅列表与编辑：`ui/RuleSubscriptionActivity.kt`、`ui/RuleSubscriptionEditActivity.kt`、`ui/RuleSubscriptionRecyclerAdapter.kt`、`ui/OutboundTagPicker.kt`、`ui/RuleSubscriptionUi.kt`。
- 存储与编排：`handler/RuleSubscriptionParser.kt`、`RuleSubscriptionUrl.kt`、`RuleSubscriptionStore.kt`、`RuleSubscriptionCoordinator.kt`、`RuleSubscriptionManager.kt`、`dto/entities/RuleSubscriptionItem.kt`；规则订阅元数据存于独立 key `pref_rule_subscriptions`，不改上游节点订阅。
- 路由与核心配置：`dto/entities/RulesetItem.kt`（可选 `ruleSubscriptionId` 关联）、`core/CoreRoutingRuleMapper.kt`、`core/CoreConfigManager.kt`、`core/CoreConfigContextBuilder.kt`、`dto/V2rayConfig.kt`。策略组作为本机出口时注入独立成员 outbound 与 balancer；缺失出口显式抛出错误，不再回退 `proxy`。
- 测试：`app/src/test/java/com/v2ray/ang/handler/RuleSubscriptionParserTest.kt`、`RuleSubscriptionCoordinatorTest.kt`、`app/src/test/java/com/v2ray/ang/core/CoreRoutingRuleMapperTest.kt`。
- 兼容修复：`ShadowsocksFmtTest.kt` 补充缺失的 `android.util.Log` import，否则单测源码无法编译。

### 5.2 验证结果

- 针对性单测通过（13 项）：`RuleSubscriptionParserTest` 5、`RuleSubscriptionCoordinatorTest` 6、`CoreRoutingRuleMapperTest` 2。验证了 Shadowrocket DOMAIN / DOMAIN-SUFFIX 解析、不支持项忽略、URL 校验与脱敏、添加/刷新/编辑/删除、失败空结果保留上次有效版本、保序、出口选择保留、缺失出口显式错误、核心规则与 balancer 映射及顺序。
- Debug 构建通过：`assembleFdroidDebug`（`ABI_FILTERS=arm64-v8a`）成功产出 APK。
- 全量单测中既有 `UtilsTest` 仍有 2 项失败（`[::1]:80` 与异常 CIDR 处理），与本次改动无关；本次新增测试全部通过。
- 公开烟测输入（仅手工验证，不写入任何默认值或代码凭据）：`https://raw.githubusercontent.com/lihuu/Rules-For-Quantumult-X/main/Generated/GeoSite/latest/shadowrocket/twitter.list`。
