# bench/power：免 Root Android 代理短功耗基准

本目录只使用 Python 3 标准库、`adb` 和本机 Android SDK 的 `javac` + `d8`。
用于在**不 Root、不安装 APK、不改 VPN 配置**的前提下，做固定时长、固定流量的短功耗 A/B 对比：

- **A**：关闭 V2rayNG VPN（系统 VPN 断开，路由应为 non-TUN）。
- **B**：开启 V2rayNG VPN，并由用户**事先手动配置**为 `DIRECT`（直连）规则（路由应为 TUN）。

工具不会切换 VPN、不会改路由规则、不会改系统设置；每轮开始前只打印中文提示并等待用户按 Enter 手动确认。

> **重要限制**
>
> - 路由检查用 `ip route get <目标IP> uid 2000`，只能核实流量是否走 TUN 接口（以及是否符合预期 TUN/non-TUN）。
> - 它**无法**仅凭路由区分 V2rayNG 内部走的是 `DIRECT` 还是远端代理；`vpn_direct` 轮次会明确写入
>   `"direct_vs_remote_verified": false` 和 `"requires_external_direct_verification": true`。
>   请通过 V2rayNG 日志、上游出口 IP 等外部方式自行核对 DIRECT 规则。
> - `direct_vs_remote_verified=false` 时，分析器**只能报告两种测试条件（A: VPN 关闭 vs B: VPN+已配置 DIRECT）的整机耗电差异**，
>   不能断言某个 App 或 DIRECT 规则真的省电；单轮测量更不能推断收益。
> - 结论还要求严格 ABBA 顺序、两次同条件 AA 噪声、同设备/同 host/同速率/同时长、路由一致、无重复输入；
>   跨轮电池温度漂移过大也会判为无效。
> - 无效轮次不进入结论：无电量计、检测到充电、温度漂移超限、数据量/时长错误、路由不符或
>   UID 2000 路由无法确认等都会打上 `flags` 并令 `valid_for_energy=false`。

## 文件

- `power_bench.py`：主程序（`build-dex` / `single` / `suite` / `analyze`）。
- `traffic_gen.py`：Mac 侧定长限速 TCP 流量发生器。
- `java/PowerDownloadClient.java`：极简 Java 定长下载客户端，运行时用 `javac` + `d8` 编译成 dex。
- `tests/test_power_bench.py`：离线单测（本地回环真实传输、真实编译 dex、模拟数据解析/判定/分析）。
- `.gitignore`：忽略本目录临时产物。

## 协议与安全边界

- 手机端：把临时编译出的 dex `adb push` 到 `/data/local/tmp/v2rayng_power_bench_<随机>.dex`，
  随后**立即 `chmod 444`**（新版 Android 的 `app_process` 要求 dex 只读），再用 `app_process` 运行
  `PowerDownloadClient`；结束只删除本次随机创建的远程 dex。不安装 APK，不访问应用私有目录。
- 参数安全：`--proxy-package` 只接受纯 Android 包名（拒绝空格、冒号、分号和 shell 元字符），所有远端
  shell 参数均经校验或 `shlex.quote`，远端命令不拼接任意字符串。默认包为本次 fdroid 版
  **`com.v2ray.ang.fdroid`**。
- CPU 采样：用 `ps -A -o PID,NAME,ARGS` 查找同包普通进程与**同包冒号 VPN 进程**（`pkg:...`），再对各自
  PID 取 `top` 并求和；只有包含实际同包冒号 VPN 进程时 `proxy_cpu.represents_vpn` 才为 `true`，
  否则写明 `reason` 并加 `proxy_cpu_not_representative_of_vpn` 警告。CPU 仅作尽力参考，不参与能耗有效性判定。
- 协议：客户端连接 Mac 上指定 IPv4 的临时端口，Mac 侧按目标速率发送**恰好 `expected_bytes`** 字节后关闭写端；
  客户端校验收到字节数、EOF、是否多出字节，输出一行 `POWER_BENCH_RESULT {...}`。两端都不访问任何文件数据。
- 网络限制：`--host` 必须是显式私网 IPv4（如 Mac 的 Wi-Fi 地址 `192.168.x.x`），拒绝回环、公网、组播等；
  Mac 侧监听 socket 也只绑定该 IPv4。默认每轮 **45 秒、1 MiB/s**（固定 45 MiB）；时长上限 300 秒、
  速率上限 20 MiB/s。测量时请关闭手机充电，并保持 Wi-Fi 和屏幕状态稳定。

## 本次 fdroid 版最短流程

1. 使用本次 fdroid 版（默认 `--proxy-package com.v2ray.ang.fdroid`），手机开启 USB 调试并与 Mac 处于同一 Wi-Fi。
2. 在 V2rayNG 中**关闭“绕过局域网”**，确保访问 Mac 局域网的流量也进入 VPN TUN（否则 B 轮路由检查会失败）。
3. 在 V2rayNG 路由规则最前面加入**Mac 局域网地址的最前精确直连规则**（精确 IPv4 → `DIRECT`，顺序最前；
   不要只依赖宽泛规则），并用应用日志/上游出口核对确实命中 DIRECT。
4. 关闭手机充电；记下 `adb devices` 的 serial 和 Mac 的 Wi-Fi IPv4（`ipconfig getifaddr en0`）。
5. 跑一次完整对比并分析（默认 45 秒/轮，`ABBA+AA` 共 6 轮）：

```bash
python3 bench/power/power_bench.py suite \
  --serial <手机serial> \
  --host <Mac的WiFi IPv4> \
  --plan ABBA+AA \
  --out-dir bench/power/results/run1

python3 bench/power/power_bench.py analyze \
  --inputs bench/power/results/run1
```

`--duration` 默认 45、`--rate-mib` 默认 1.0，通常无需填写。工具会在每轮提示手动切换/确认 VPN 状态；
B 轮还必须自行确认 DIRECT。**单轮（`single`）只能做流程自检，不能推断收益**，分析器会拒绝单轮或不足重复的输入。

## 用法补充

### 编译 dex（可选自检）

```bash
python3 bench/power/power_bench.py build-dex --out /tmp/PowerDownloadClient.dex
```

### 单轮测量（仅自检）

```bash
python3 bench/power/power_bench.py single \
  --serial <手机serial> \
  --host <Mac的WiFi IPv4> \
  --condition vpn_off \
  --series single \
  --out bench/power/results/single_off_1.json
```

`--condition` 为 `vpn_off` 或 `vpn_direct`；默认 `--duration 45 --rate-mib 1.0 --expect-route auto`
（`vpn_off` 期望 `non-tun`，`vpn_direct` 期望 `tun`）。单轮 JSON 保存前/中/后电量样本、UID 2000 路由前后检查、
两端传输结果、代理 CPU 尽力采样及 `flags`/`valid_for_energy`/`battery.mAh_per_GiB`。

计划：`AA` = A、A；`ABBA` = A、B、B、A；`ABBA+AA` = A、B、B、A、A、A（完整对比应为 6 轮）。

### 已有 JSON 再分析

```bash
python3 bench/power/power_bench.py analyze \
  --inputs bench/power/results/run1 \
  --out bench/power/results/comparison.json
```

可用 `--noise-inputs <AA轮JSON...>` 追加 AA 噪声输入（仍会被严格校验）。

## 结果字段与严格判定

- 每轮核心字段：
  - `battery.delta_uah`：前最后一个样本 - 后第一个样本的电荷消耗（uAh，正值为耗电）；
  - `battery.mAh`：`delta_uah / 1000`；`battery.mAh_per_GiB`：按有效传输字节归一化；
  - `battery.temperature_drift_c`：单轮温度极差，默认超过 `2.0` 即无效；
  - `valid_for_energy`：无任何无效标记时为 `true`。
- 会导致单轮 `valid_for_energy=false` 的标记：`battery_read_error`、`battery_sample_missing`、
  `battery_gauge_missing`、`charging_seen`、`battery_temperature_missing`、`temperature_drift`、
  `battery_delta_invalid`、`transfer_error`、`transfer_bytes_mismatch`、`duration_mismatch`、
  `route_uid_unverified`、`route_check_failed`、`route_mismatch`。
- 分析器只接受**完整严格 ABBA + 两次 AA**（共 6 轮）：ABBA 必须按 `A(vpn_off), B(vpn_direct), B(vpn_direct), A(vpn_off)`
  顺序且标签/条件一致；AA 必须是两次同条件 `A(vpn_off)` 且排在 ABBA 之后；拒绝混入 `single`/`ab`
  或重复输入（重复文件/重复 `round_id`/重复时间戳）。所有轮次必须同设备（serial/env）、同 host/速率/时长/
  预期字节数、路由符合条件且核查通过。跨轮平均电池温度极差超过阈值（取各轮 `max_temp_drift_c` 最小值，默认 2.0°C）
  时结果无效并标记 `cross_round_temperature_drift`。
- 即使全部有效，也要求差异绝对值大于 AA 噪声极差、A/B 两组 `mAh_per_GiB` 完全无重叠，才可
  `can_infer_difference` / `can_report_condition_difference=true`；`direct_vs_remote_verified` 通常为 `false`，
  此时 `can_infer_saving` 恒为 `false`，`reason` 只说明“两种测试条件的整机耗电差异”，不归因于某个 App 省电。

## 离线测试（不会执行 adb、不联网、不部署）

```bash
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s bench/power/tests -v
```

测试包含：本地 `127.0.0.1` 回环真实 TCP 传输与多余字节检测；本机 SDK `javac` + `d8` 真实 dex 校验；
`dumpsys battery`/`ip route get`/`top`/`ps` 解析；充电/无电量计/温度漂移/数据量/时长/路由标记；
默认 fdroid 包与 shell 注入拒绝、push 后 `chmod 444`；同包冒号 VPN 进程 CPU 代表性标记；
以及严格分析的反例（单轮/混用/不完整/顺序错/重复输入/不同设备/不同负载/路由不符/AA 条件错/跨轮温漂过大/不能断言 App 省电）。

## 常见问题

- **新版 Android 上 `app_process` 拒绝执行 dex**：工具已在 push 后 `chmod 444`；若仍失败请检查 `/data/local/tmp`
  挂载选项或系统策略。
- **UID 2000 路由命令不支持**：回退到不带 `uid` 的 `ip route get` 仅作记录，但会标记 `route_uid_unverified`，
  该轮不能用于结论。
- **没有 Charge counter / 读数为 0 或负数**：标记 `battery_gauge_missing`，该器件不适合此方法。
- **B 轮路由是 non-TUN 或无法确认 DIRECT**：检查是否关闭“绕过局域网”、是否把 Mac 精确 IPv4 的最前规则设为 DIRECT，
  并外部核对日志/出口；否则该批数据不能当作 DIRECT 对比。
