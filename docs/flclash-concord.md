# Kakushi for Android 0.9.0-alpha-r1（34）：双核与 mihomo YAML 兼容范围

`ProxyService` 在独立进程 `:concord` 中启动所选的 Concord 或 Kakusu，默认 Concord。导入 mihomo 格式的 YAML 后，应用会自动转换，保留来源文件。APK 不含 mihomo 引擎。

断开后可切换到 Kakusu 0.1.0-alpha-r1。其 NaïveProxy 使用 Rust 后端；没有捆绑 Chromium 网络库。节点可用 `udp-proxy` 指向其他节点或组，TCP 仍走原节点。显式 `udp: true` 时完全忽略 `udp-proxy`，原节点不支持 UDP 时也不会改走其他节点。Concord 转换时过滤 NaïveProxy，切换不会删除源文件中的定义。

Concord 不执行节点级 UDP 委派。对其他协议的静态节点，若 `udp-proxy` 生效，转换时会将该节点替换为同名拒绝出站，TCP 和 UDP 均不可用，避免流量意外直连。组合配置只合并静态节点，委派目标须来自同一来源且一同选入；引用原配置中 URL Test 等组时请直接使用原配置。

Kakushi 使用 Kotlin、Jetpack Compose 和 Material 3。项目从 [FlClash 0.9.6（dc3f6201）](https://github.com/concord-net/FlClash/tree/dc3f620159197a3bfeb99f6d70185266d314de42) 取 Android JNI 桥，使用该版本锁定的 [Concord（1a5fa602）](https://github.com/concord-net/concord/tree/1a5fa60285bc2a864a5cd539c55a81f13b31eba0) Rust 引擎。构建目标为 Android 7.0 至 Android 17（最低 API 24，目标 API 37），单包覆盖 ARM 和 x86 的 32、64 位架构。界面含英语、日语、韩语、俄语、越南语、简体中文和正體中文。

Android 版将代理层 UDP 映射的默认空闲超时从 60 秒延长至 300 秒，与 VPN Service 的 TUN 默认值一致。两层独立计时，`tun.udp-timeout` 不控制代理层。

## 从导入到连接

| 阶段 | 检查范围 |
|---|---|
| 导入与更新 | `Profiles.kt` 调用 `ProfileBridge`。`profile/config.go` 用 `yaml.v3` 读取单份 YAML，限制别名展开，处理合并键。应用覆写和附加规则后，用所选内核的 Android 加载器离线预检。订阅须有节点或代理提供者，引用的本地提供者文件须可读；本地导入允许稍后补资源，也可仅含规则。 |
| 效果预览 | `ProfilePreview.kt` 显示通过相同离线预检的模式、端口、开关和声明数量。预检不下载提供者、不构造出站，也不测试节点。 |
| 连接准备 | 刷新组合配置，合并附加规则、覆写，准备本地资源和独立工作副本。`CoreBackend.kt` 通过 JNI 协商能力、初始化所选内核、更新上联，再带上手动选择调用 `config.apply`。 |
| 启动检查 | 拒绝配置回退、缺少告警列表、错误级告警及节点隔离、提供者清空、组成员丢失、选项未应用等指定告警。核对监听、认证策略、模式、外部提供者和手动选择后调用 `engine.start`，检查运行状态与故障。 |
| 系统接管 | 默认由 Android `VpnService` 建立 TUN 并移交描述符。Root 模式由应用单独指定透明端口与可选回环 DNS，来源和覆写无权指定。只用本地代理时需在应用中至少开启一个 HTTP、SOCKS 或混合端口。 |

运行中，`ConcordReadiness.kt` 处理资源更新并复核选择；服务订阅引擎状态并主动检查健康。启动失败或确认失联时结束会话。TUN 释放后的流量行为取决于 Android 网络与 VPN 锁定设置。

## 转换和迁移边界

Root 接管（TProxy、eBPF）和 DNS 劫持同时开启时，未设置 `sniffer.enable` 的配置会默认从 TLS / QUIC 的握手恢复纯 IP 连接的域名，默认端口为 443、8443。显式填写的协议、端口、跳过列表和目标覆写选项优先。要关闭自动恢复，请在「内核设置 → 协议嗅探」选择「停用」。只有在握手能识别出目标域名时才会恢复。

- **应用覆写。** `profile/overrides.go` 按允许字段读取来源设置，再应用受限 YAML 覆写，最后应用界面专用字段。逐配置附加规则排在原规则前。来源中的入站端口、额外监听器、外部控制器、TUN 和 DNS 监听不直接启用。未设置空组回退策略时默认拒绝。
- **本地端口。** 默认关闭，开启后仅绑定回环地址。认证、免认证网段和来源允许／拒绝列表取自主配置。若来源允许且未设认证或豁免回环地址，其他本机应用也可能使用代理。更新订阅后应复查。
- **DNS 与 TUN。** 来源 DNS 缺省、为空或关闭时默认使用内置 fake-IP 和系统解析；显式覆写关闭 DNS 时改用内置公共 DNS 加系统解析。`system://` 跟随 Android 上联。TUN 使用 Concord 的 Rust 网络栈，应用控制 MTU、IPv6 路由、DNS 劫持及 CUBIC、Reno、BBR 拥塞控制。来源的其他栈选项不会切换实现。
- **地理数据库。** 工作副本使用 GeoIP MMDB、ASN MMDB 和 GeoSite 数据，不复制 `GeoIP.dat`。每种数据库优先使用当前配置手动导入的文件，其次使用全局数据库和 Concord 缓存。首页连接前先提示补齐缺库，下载不占用 `config.apply` 的时限。工作副本只写入所选在线源的 URL；手动模式下 URL 为空。启动前等待主规则所需的 ASN 数据。
- **提供者。** 代理及规则提供者支持 `inline`、`http`、`file`。HTTP 缓存由 Concord 管理；本地文件通过路径和文件类型检查后复制为快照，修改原文件需重启会话。预检查找两种 DNS 策略引用的规则提供者。规则提供者解析后为空或跳过了条目时拒绝发布。外部提供者需核对数量、更新时间、非空条目和告警；刷新失败时仍可能沿用有效快照。
- **旧数据。** `ProfileStore.kt` 保留旧 `mihomo` 目录名用于识别历史配置。没有应用选组快照时，`profile/selections.go` 只读迁移旧缓存中的手动选择，过滤已删除的组。现有组的目标失效会阻止连接，可重置该配置的手动选择。旧 AGE 加密主配置可导出原文件，无法解密预览或运行；连接需重新导入未加密 YAML。
- **协议。** 节点分享链接由 `profile/links.go` 单独转换，不添加 AnyTLS + REALITY 支持。YAML 结构检查通过后，仍可能遇到 Concord 不支持、忽略或隔离的协议、规则及字段。实际兼容性还取决于提供者内容和远端握手。

## Kakushi 界面与 FlClash 的区别

| 功能 | Kakushi 的实现与限制 |
|---|---|
| 手机、平板与电视 | 共用引擎、配置目录和授权记录。手机、平板可编辑和推送配置；电视使用遥控器选择已有配置和节点，接受已授权控制端的配置。 |
| 导入与组合 | 支持批量 HTTPS 订阅、节点分享链接、Base64 文本、扫码和图片识码。组合配置从来源主文件的 `proxies` 选节点，使用自己的组和规则；仅有提供者的配置无法作为组合来源。 |
| 配置与备份 | 配置可编辑、排序、更新、预览和导出。支持本地与 HTTPS WebDAV 加密备份。组合恢复为本地快照，需重新建立来源关联。 |
| 地理数据库 | 在「设置 → 地理数据库」手选 GitHub、jsDelivr 或 jsDelivr (Cloudflare)。中断时仅在原来源重试，失败后可手动更换。自动更新默认关闭，可选每天、每周或每月（30 天），仅在已选择在线源、代理已连接且未暂停、网络非计费时运行。 |
| 应用分流 | 允许和拒绝名单独立保存，按包名前缀建议并标注共享 UID。连接归属查询从 Android 10 起可用，共享 UID 只取首个包名，应用排行和进程匹配受此限制。 |
| 提供者与节点 | 可查看代理及规则提供者、更新 HTTP 或文件提供者、选择节点和手动测速。同名规则与代理提供者共用按名称查询的接口，此时仅允许更新规则提供者。手动测速设置不改写自动健康检查。 |
| 连接检查 | `ConcordInspect.kt` 支持查看、筛选、排序和关闭连接，检查规则、日志及节点；另有 DNS 查询与缓存操作。首页显示会话概览，可按需统计应用、站点和节点排行，历史记录保留汇总流量。 |
| 自动化与扩展 | 提供磁贴、快捷方式、可选开机恢复和外部启停。TProxy 和 eBPF 可按 SSID、BSSID 暂停或恢复接管。未接入 FlClash 的逐配置 JS、Tailscale 网络管理或 HTTPS 重写界面。打包 tsnet 辅助库不会自动启用这些功能。 |

工作副本可能含凭据，应用在 `config.apply` 返回或失败后尝试删除；异常退出可能留下文件，资源快照和缓存也会保留。排障时避免分享原始配置、RPC 帧或未脱敏的连接详情。

## 验证范围

[构建说明](../concord-build/README.md)列出固定输入、JNI 和 x86 适配、选组与规则保护、平台 DNS 修补及 APK 核验。[Linux/JVM 联调](../concord-build/README.md#jvm-integration)覆盖离线转换与宿主进程交互。`tools/check-concord.py --apply` 用合成样本对照 Concord 的 Android 模式预检与 Linux `config.apply`，未经过应用覆写，也不启动 TUN。协议握手、真实线路、系统分流、切网和耗电需另行验证。
