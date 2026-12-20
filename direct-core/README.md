# V2rayNew 独立内核

[第一阶段规格](../docs/direct-core-spec.md) · [Android 接入和统计](native/docs/README.md) · [配置示例](policy/examples/basic.json)

本模块单独构建。现有客户端、订阅、HEV 模式和 Xray 模式维持原样。接口面向 Android 的 VpnService。发往 Direct 的连接仍经过 TUN、lwIP 和系统套接字。没有 root、路由表绕行、Xray 出站或本地 SOCKS 转发。v1 只把获准的 TCP 和 UDP 发给目标。

## v2 · 域名分流与代理

[第二阶段规格](../docs/direct-core-v2.md) · [配置及规则](engine/route/README.md) · [协议与测试](engine/outbound/README.md)

选择一个 AAR。默认构建的 direct-core.aar 仅含 v1。设置 WITH_ENGINE=1 生成 direct-engine.aar，保留 v1，并额外打包 libdcengine.so。两个包的类名相同，不能同时引入。

从仓库根运行以下命令。沿用下方的 JDK、NDK、ANDROID_JAR 和 HEV_SRC 设置。Go 版本见 engine/go.mod。检查脚本会创建本地临时密钥和回环服务端，注入合成的 TUN 报文，不连接公网节点。

```sh
(cd direct-core/engine && go test -race -tags with_utls ./... && go vet -tags with_utls ./...)
WITH_ENGINE=1 bash direct-core/checks/check.sh
WITH_ENGINE=1 OUTPUT_DIR="$(mktemp -d)" bash direct-core/package-android.sh
```

Android 消费方需要声明 INTERNET、获得 VPN 授权，用全新 Builder 设置与 JSON 一致的 MTU、双栈地址、IPv4/IPv6 默认路由和 VPN 内 DNS 地址。通过 DirectCoreVpn.establishGuarded(builder, service) 排除自身，返回非空后调用 DirectCore.startEngine(json, pfd.getFd())。启动失败要报告错误并释放此次创建的描述符，禁止自动切换到 v1。正常停止、撤销或换配置时，先在工作线程调用 DirectCore.stop()，再 DirectCoreVpn.closeGuarded(pfd)。不要把含 UUID 的 JSON 写入日志。接入前需单独验证与现有 Go 运行时共存及 Android 动态加载。

### 规则集刷新

逐行规则格式见[配置及规则](engine/route/README.md#逐行规则v2)。Go 只接收快照，不访问订阅地址。消费方可在工作线程主动调用 `RuleSubscriptions.refresh(sources, current, validator)`：`sources` 为规则集标识到 HTTPS 地址的映射，`current` 为旧快照。调用方可通过 `validator` 校验候选快照和完整配置，成功返回后再替换旧快照并将新快照填入 `ruleSets`。下载或校验失败时继续使用旧快照，不应用部分结果。工具不持久化、不定时刷新，也不重启内核。

`WITH_ENGINE=1 bash direct-core/checks/check.sh` 会先用 Java 11 兼容模式运行订阅测试。测试使用模拟连接，不访问真实规则源。

## v1 · 仅直连配置

Go 在启动前把 JSON 编译为行格式，C 再校验并执行首条匹配。支持 IP 网段和 TCP、UDP 或任意协议（目前只处理 TCP 和 UDP）。显式设置 default。测试建议用 reject，避免意外放行。配置示例只允许文档网段，用于校验格式。

```sh
cd direct-core/policy
go run ./cmd/direct-policy < examples/basic.json
```

可直接把输出作为字符串传给 DirectCore.start。修改配置后先停止再重启。DNS 采用普通 IP 规则。v1 没有 FakeIP、域名选路、订阅解析或代理协议，不能用作日常默认代理。Java 调用层应使用新建、尚未设置应用名单的 Builder，声明正确的地址、路由和与策略相同的 MTU。调用方负责排除自身、申请 VPN 权限、处理撤销和关闭 fd。

## 复现

从仓库根执行。先确保 HEV 及嵌套依赖已初始化到 gitlink 对应提交。HEV_SRC 默认为当前工作树的 hev-socks5-tunnel，也可以指向同版本已初始化的只读工作树。脚本只在临时副本打补丁，输出构建路径。

```sh
(cd direct-core/policy && go test -race ./... && go vet ./...)
bash direct-core/native/scripts/run-host-tests.sh
bash direct-core/checks/check.sh
```

第二条覆盖配置、超时、异常、半关闭和重复启停。第三条把 Go 输出交给 C，使用独立 IP 匹配参考实现比较，再以本地数据报套接字代替 TUN，向真实回环服务发包。macOS 下还用宿主 JVM 加载 JNI 验证签名和未授权 fd。宿主回环专用宏仅改变 lwIP 的虚拟接口地址，避免回环目标在进入透明监听器之前被 lwIP 自行接收。Android 构建不启用此宏。

```sh
# ANDROID_NDK_HOME 指向 NDK，ANDROID_JAR 指向平台 android.jar
export OUTPUT_DIR="$(mktemp -d)"
bash direct-core/package-android.sh
```

生成 direct-core.aar，包含 Java 接口、保留规则和四种 ABI 的 libdirectcore.so。预编译策略模式不依赖 Go 运行时。可选的 gomobile 实验只适用于独立消费方。现有 libv2ray.aar 同样包含 libgojni.so，不能把两个 gomobile AAR 直接并入同一个 APK。将来要在现有 App 里动态编译配置时，可将 Go 入口合并到同一个绑定包，也可以由客户端按契约生成配置。

## 验证边界

本轮验证使用 macOS、JDK 21、NDK 27.0.12077973 和 Android 36 平台头文件，单独打包。尚未在 Android 启动，未运行设备、模拟器或日常代理流量。回环测试不能衡量移动网络性能、CPU 或续航。下次对照测试沿用规格中的 ABBA 方法，特别检查 VPN 撤销、断网重连、UDP 多目标、双栈 DNS、fd 释放和待机唤醒。
