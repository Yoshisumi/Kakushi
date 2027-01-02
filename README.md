# Kakushi

**简体中文** · [Русский](README.ru.md) · [فارسی](README.fa.md) · [العربية](README.ar.md)

Kakushi 是支持 Android 和 OpenWrt 的开源代理客户端。

**Kakushi for OpenWrt（预发布）**：[下载 0.2.2-r1](https://github.com/Yoshisumi/Kakushi/releases/tag/openwrt-v0.2.2-r1) · [安装与使用](openwrt/README.md)。按固件的包管理器选择：`opkg` 选 IPK，`apk` 选 APK。

目标架构：`x86_64`、ARMv7（`arm_cortex-a15_neon-vfpv4`）、ARMv8-A（`aarch64_generic`）。两个 ARM 版本仅在 QEMU 用户态模拟下测试，尚未在真机上测试。


## Kakushi for Android

[Android 预发布版 0.9.0-alpha-r1](https://github.com/Yoshisumi/Kakushi/releases/tag/v0.9.0-alpha-r1)

手机和电视都可以在断开连接后进入「设置 → 内核设置」切换内核。默认使用 Concord。仅 Kakusu 内核支持 NaïveProxy 协议。切换不改写原始 YAML，两套内核分别保存手选节点。控制已配对的 OpenWrt 时，页面按路由器提供的功能显示操作。

Android 版适用于手机、平板和电视，支持 mihomo 格式的 YAML、HTTPS 订阅和节点分享链接。配对局域网内的设备后，可以推送配置、切换节点。下文介绍 Android 版的安装、使用和构建。

[Android 最新版](https://github.com/Yoshisumi/Kakushi/releases/latest) · [安装](#选择安装包) · [快速开始](#开始使用) · [地理数据库](#地理数据库) · [功能概览](#功能概览) · [从源码构建](#从源码构建)

## 选择安装包

大多数手机、平板和电视选 `ARM` 版，部分模拟器和电脑选 `x86` 版。不确定架构时选通用版。

下表中的 `VersionName` 代表版本号。请到 [Android 最新发布页](https://github.com/Yoshisumi/Kakushi/releases/latest)查看文件大小并下载 APK。

| 适用设备 | 安装包 | 支持的 ABI |
|---|---|---|
| ARM 手机、平板、电视和电视盒子 | `Kakushi-VersionName-arm.apk` | `armeabi-v7a`、`arm64-v8a` |
| x86 设备及 x86 系统镜像 | `Kakushi-VersionName-x86.apk` | `x86`、`x86_64` |
| 不确定架构 | `Kakushi-VersionName.apk` | 以上四种 |

## 开始使用

1. **导入配置。** 在首页点「导入配置」或当前配置名，进入「配置管理」。点「导入配置」，选择 YAML 文件、扫码或粘贴 HTTPS 订阅或节点分享链接。确认目标配置已标为「当前」，否则点开它并选择「使用此配置」。
2. **准备地理数据。** 如果规则或 DNS 用到了 `GEOSITE`、`GEOIP` 或 `IP-ASN`，建议先在「设置 → 地理数据库」点「下载全部」。其他配置可跳过这一步。
3. **启动连接。** 点首页启动按钮。默认通过 Android 的 VPN Service 接管流量，首次使用按系统提示授权，无需 Root。
4. **选择节点。** 打开底栏「代理组」，在可手动选择的组里点选节点。要检查分流结果，打开「首页 → 运行详情 → 连接」，查看请求匹配的规则与代理链。

只想给指定应用提供本机代理端口？先在「设置 → 内核设置」开启 HTTP、SOCKS 或混合端口，再到「设置 → 网络」关闭系统流量接管。在目标应用中填写 `127.0.0.1` 和对应端口。

### 地理数据库

在手机「设置 → 地理数据库」中，**全局数据库**供本机所有配置共用，**当前配置**下的文件只对所选配置生效。数据库与 APK 分开下载；即使还没导入配置，也可以先下载全局库。

| 规则 | 全局库文件 | 手动导入时选择 |
|---|---|---|
| `GEOSITE` | `GeoSite.dat` | `geosite.dat` |
| `GEOIP` | `Country.mmdb` | `Country.mmdb` 或 `geoip.metadb`，不能用 `GeoIP.dat` 替代 |
| `IP-ASN` | `ASN.mmdb` | `ASN.mmdb` 或 `GeoLite2-ASN.mmdb` |

每种库独立选择：**当前配置手动导入 → 全局数据库 → Concord 缓存或按需下载**。例如，只为一个配置导入 `Country.mmdb`，它仍会使用全局的 GeoSite 和 ASN。更新全局库不会覆盖手动文件。

- **手动导入：** 在「当前配置」下核对配置名，点对应的数据库行，选择文件即可导入或替换。单个文件上限为 128 MiB。
- **下载与更新：** 首次打开或连接前缺库时，选择 GitHub、jsDelivr 或 jsDelivr (Cloudflare) 下载 [MetaCubeX/meta-rules-dat](https://github.com/MetaCubeX/meta-rules-dat)。两个镜像的缓存可能晚于 GitHub。传输中断时会在同一来源重试一次，换源由你决定。失败时可按文件查看原因，再重试、换源或在手机和平板上从本地导入。至少一份库校验并保存成功后，才会记住新来源。
- **电视导入：** 手机使用 0.8.6 或更新版本，电视使用 0.8.5 或更新版本，连接同一局域网。电视选「从手机导入」，手机打开「已配对的设备 → 控制其他设备 → 扫码」。核对三份库，可逐项选择文件，然后点「发送三份数据库」。二维码五分钟内有效，仅限一次导入。
- **自动更新：** 默认关闭，可选每天、每周或每月（30 天）。选定在线源、代理已连接且未暂停、网络非计费时由 Android 调度。手动导入后如需联网更新，请重新选择在线源。
- **确认生效：** 页面显示来源、大小和本机更新时间。若当前连接使用的库有变化，点「重启连接」即可载入，也可以等下次连接再生效。

### 手机与平板

手机底栏从左到右是**主页、代理组、已配对的设备**。长按图标可查看名称。三个标签在同一个窗口里切换，顶部标识、设置按钮和底栏保持固定，内容从下往上淡入。代理组和设备标签按返回键或完成返回手势可直接回到主页。平板会按可用窗口和字号调整分栏、代理组与节点列数，分屏后也会重新布局。

设置等页面的列表可滚动到屏幕底边，最后一项和固定操作会避开系统导航、键盘与重启提示。窗口很矮时，重启连接操作移到顶栏；宽度不足时，点顶栏的「更多操作」查看折叠的按钮。

连接期间也可导入文件、订阅和节点链接；新配置会加入列表，当前连接和选中的配置保持原样。断开后可以切换使用。若在系统授权期间更换或改写了启动配置、另行启停了连接，原启动请求会取消，核对后可重新点击启动。

### 两台 Kakushi 之间的配对

1. **被控端**：在「设置 → 自动化与配对 → 配对其他设备」或底栏第三页进入配对，选择「控制本机」。两台设备连到同一 Wi-Fi 或以太网时，保留默认端口 `42570` 或选择另一个空闲端口，点击「生成配对码」。Android 17 请允许本地网络访问。
2. **控制端**：选择「控制其他设备」，扫描二维码、从相册识码，或粘贴一次性链接。也可手动输入显示的地址和端口、设备指纹及八位验证码。核对目标后点「配对」。
3. **被控端**：比对两边显示的控制端指纹，在 60 秒内允许。二维码、链接和手输码共用一次邀请，5 分钟到期；取消、重新生成、使用一次或连续输错五次即失效。请勿公开含邀请码的截图。

可配对多台设备，两个方向分别授权，最多保存 32 条记录。开启配对无需开启外部 Intent 控制。**新配对会授权对方完全控制 Kakushi，包括访问私密配置和备份。** 旧版授权保留基本控制；如需完全控制，请将两台设备上的 Kakushi 更新到最新版后重新配对。

- **基本控制**：查看状态、速率，启停代理，恢复暂停的接管，切换模式、节点和已有配置。切换配置前请先断开连接。
- **配置和备份**：发送 YAML、复制配置与资源、添加和更新订阅，编辑、选用或删除配置，以及加密备份、合并恢复。在线时可追加配置；推送不会覆盖当前选择。发送 YAML 和复制资源不带已保存的订阅链接，要在对方设备上持续更新请添加 HTTPS 订阅。配置正文和资源本身可能含凭据。备份口令只在操作备份的手机上使用。
- **设置**：管理网络、应用访问控制、内核、DNS、嗅探、分流规则、地理数据库、开机与 Wi-Fi 策略、外观和主页组件。外观和主页组件用于手机界面，电视界面保持深色。需要重启连接时按提示操作。
- **运行工具**：查看概览、连接、脱敏日志、流量统计、规则、提供者与地理数据库，执行节点延迟测试、断开连接、更新提供者、DNS 查询和缓存清理。节点、代理组、提供者和排行可跨页搜索。列表过大或无法核对完整列表时，页面会标明仅搜索、处理当前页。

远程备份可跨页勾选最多 128 个配置，按需包含配置资源，每份备份最多 18 MiB。复制与备份均不含地理数据库，请在远程「设置 → 地理数据库」中单独发送。恢复会添加副本；若连接中断且未收到操作结果，先刷新核对，再决定是否重试。

Android 系统权限、Root 授权、界面模式和设备信任由被控设备的用户决定。远程启动适用于本机端口模式和已获授权的 VPN Service；Root 接管在被控端启动。若配对结果未确认，请在被控端核对设备列表，重新配对或撤销授权。

远程控制默认关闭。关闭时生成配对码只临时监听，取消或过期会自动停止。配对成功后，所有已授权设备都能控制本机。远程启动代理时，请保持被控端的设备服务运行。

设备服务独立于代理，停止代理后仍可操作。点通知的「关闭」或关闭「允许已配对的设备控制本机」即可停止监听。断网或切换网络时会保留开启状态，网络恢复后自动重试原端口。已配对设备在地址和端口可达后即可直接重连。地址变动时可在控制端编辑设备，身份不变。要撤销权限，请在**被控端**的设备列表中取消对应配对。

## 功能概览

- **配置与订阅**：按名称或订阅主机搜索、拖动排序、定位当前项、批量导入和更新、失败项重试、自定义 User-Agent、二维码分享。取消批量导入时保留已导入项。可查看订阅用量、配额、超额状态、剩余天数和到期时间。
- **编辑与覆写**：文件管理支持编辑、导出、上一版还原、附加规则和覆写效果预览。YAML 编辑器支持撤销、重做、双向循环查找和旋转保留草稿。覆写页可搜索字段名、只看已覆写项。
- **组合配置**：从 1–16 份来源主文件的 `proxies` 中选取全部或指定节点，自建组和规则。仅含提供者的配置无法用作来源。手动组可批选当前筛选结果。连接前按来源刷新；直接保存组合的 YAML 会在确认后将其转为本地副本。
- **代理组**：按配置顺序显示可见组，可只显示能手动选节点的组。列表将组名开头的表情移到图标位，忽略前导空格和零宽空格；没有表情时显示地球。点详情页顶部的完整组名可搜索和切换代理组。搜索框右侧图标显示当前列数，点击按一、二、三列循环，记住上次选择。支持逐层查看单选组去向、名称或延迟排序、隐藏失败节点、定位当前项和批量测速。手动测速默认使用 `https://www.gstatic.com/generate_204`，超时 5 秒，可设 HTTPS 目标和 1–15 秒超时。
- **运行详情**：查看与更新提供者、搜索规则、按时间或累计流量浏览和关闭连接。可按目标、进程、协议、规则或代理链筛选。支持 DNS 查询、缓存管理、复制单条日志或导出筛选结果。请勿公开订阅链接、配置正文或带有私人信息的连接详情。
- **首页与用量**：实时双向网速图。「外观 → 首页卡片」可添加和排序运行时长、连接数、服务内存（RSS）和今日流量。日／周／月历史图支持点选和长按滑动。本机历史按小时汇总；应用、站点、出站排行需单独开启，仅保留在当前会话内存中。
- **网络**：VPN Service、TProxy、eBPF，支持 IPv6、绕过局域网、DNS 劫持和分应用访问控制。允许和拒绝名单独立保存，支持批量管理、反选、导入导出、共享 UID 提示。点「推荐」直接勾选当前结果中的推荐应用，保留已有选择。Kakushi 自身不参与接管。VPN Service 可调 MTU 和 CUBIC、Reno 或 BBR 拥塞控制，Android 10+ 可设置计量网络和系统 HTTP 代理。
- **备份**：可将密码保护的 `.kakushi` 备份保存到本地或 HTTPS WebDAV。合并恢复创建本地副本，组合恢复为静态快照。默认不包含配置。订阅更新地址、旧 AGE 身份密钥和 WebDAV 凭据不随包迁移。选入的配置和资源可能含密码、密钥或地址，请妥善保管。
- **快捷操作**：[桌面长按菜单](docs/shortcuts-preview.png)、快捷设置磁贴、通知网速、可选开机恢复。`clash://install-config`、`clashmeta://install-config` 需确认后导入。外部启停默认关闭；开启后其他应用可调用 `app.yoshisumi.kakushi.action.` 前缀的 `START_CLASH`、`STOP_CLASH`、`TOGGLE_CLASH`。

<a id="build-from-source"></a>

## 从源码构建

以 Debian 13 x86-64 为例，准备 Git、Python 3.13、JDK 21、Go 1.26.12、Android SDK Platform 37.2、Build Tools 37.0.0 和 NDK 29.0.14206865。设置 `JAVA_HOME`、`ANDROID_HOME`，将 Java 和 Go 加入 `PATH`。自定义 NDK 路径用 `ANDROID_NDK_HOME`。其余系统工具和缓存设置见[原生构建说明](concord-build/README.md)。

在项目根目录执行。源码包使用第一条命令离线恢复上游；普通检出缺少随包对象时，将第一条换成 `python3 tools/sources.py --fetch`。

```bash
python3 tools/sources.py
python3 concord-build/prepare.py
./gradlew --max-workers=2 :app:assembleDebug :app:assemblePerformance
```

Gradle 校验 [FlClash 与 Concord 的固定提交](NOTICE.md)，从 Git 对象生成构建副本。Kakusu 0.1.0-alpha-r1 使用 `concord-build/kakusu/` 中固定摘要的源码归档。上游工作树的本地修改不会进入副本。`concord-build/` 构建两个 Rust 引擎、各自的 FlClash Android JNI 桥和共享的 Go tsnet 辅助库；`profile/` 单独构建离线配置适配库。构建无需 mihomo、Flutter、Prism UI 或 CMFA 检出。

`prepare.py` 准备 Rust 1.100.0、目标标准库和 tsnet 专用 Go 1.27.3 等工具。配置适配库使用 `PATH` 中的 Go 1.26.12。首次准备工具和 Gradle、Go、Cargo 缓存可能需要联网。缓存齐备后可给 `./gradlew` 加 `--offline`，同时禁用原生构建的模块下载。

| 本地产物 | 用途 |
|---|---|
| `app/build/outputs/apk/performance/app-performance.apk` | 本地性能测试；启用 R8 和资源收缩，关闭调试 |
| `app/build/outputs/apk/debug/app-debug.apk` | 开发调试，未启用 R8 |

默认构建四种 ABI 的通用 APK。`debug` 和 `performance` 在本地共用包名和本机调试签名。覆盖安装要求签名一致；公开发行请使用受保护的发行签名。

要复现双架构安装包，在 `app/build.gradle.kts` 的 `defaultConfig` 中将 `ndk.abiFilters` 改为以下一组，再执行 `./gradlew :app:assemblePerformance`。两次构建使用同一输出路径，切换架构前先另存 APK。

| 目标 | `defaultConfig` 中的配置 |
|---|---|
| ARM 32/64 位 | `ndk { abiFilters += setOf("armeabi-v7a", "arm64-v8a") }` |
| x86 32/64 位 | `ndk { abiFilters += setOf("x86", "x86_64") }` |

该设置筛选打包进 APK 的原生库，包括双核和各自的 JNI 桥。原生构建任务仍会准备四种 ABI。核验分包时给 `verify-apk.py` 传入 `--family arm` 或 `--family x86`；核验整个依赖目录前请恢复默认的四种 ABI 并重新构建。

## 测试、核验与归档

```bash
CGO_ENABLED=0 TEST_NATIVE=1 bash profile/build.sh "$PWD/build/testNative/lib"
./gradlew --max-workers=2 :app:lintDebug :app:testDebugUnitTest
python3 tools/verify-apk.py
python3 tools/verify-apk.py --performance app/build/outputs/apk/performance/app-performance.apk
python3 tools/dependency-notices.py --variant debug
python3 tools/dependency-notices.py --variant performance
```

普通 JVM 测试会跳过依赖宿主原生库的用例。[Linux/JVM 联调](concord-build/README.md#jvm-integration)另含 Rust 定向测试、配置转换、JNI、进程和模拟 TUN。`verify-apk.py` 核对签名、清单、资源、许可、DEX/JNI、Go 模块、API 24 强导入及 ZIP/ELF 16 KiB 对齐。追加 `--upgrade-from OLD.apk` 可与低版本 APK 比较应用 ID、签名和版本号；同版本修订使用 `--replace-from OLD.apk`，要求版本名和版本号均相同。实际安装升级、系统接管、切网及 16 KiB 页设备运行需另测。

归档前保持两个上游检出干净，目标文件须不存在：

```bash
python3 tools/sources.py --check-archive-inputs
version=$(awk -F'"' '/^[[:space:]]*versionName = / {print $2; exit}' app/build.gradle.kts)
python3 tools/sources.py --archive "release/${version:?}/Kakushi-source-${version}.tar.gz"
```

归档脚本收录应用源码、测试、Gradle Wrapper、适配脚本、许可和固定版本的构建输入。FlClash 只取 Android JNI、许可及必要元数据；Concord 排除 Windows 专用 Wintun DLL。Kakusu 随附源码归档和许可。分发前请在干净目录还原并重建，随 APK 提供匹配的完整对应源码、构建与安装说明及所需声明。

## 许可与致谢

Kakushi 使用 [GPLv3](LICENSE)。[NOTICE.md](NOTICE.md) 列出上游、转换器沿革、署名及修改。Android 接入参考 Clash Meta for Android，导航与 Nothing 设置样式参考 uTashiori Android。Concord 的 `THIRD_PARTY_NOTICES.md` 和各依赖的原有声明随各自许可保留。

在「设置 → 关于 → 开源许可与致谢」可离线阅读许可，按库名、版本或声明搜索依赖。目录及补充来源见 [dependency-notices.json](docs/dependency-notices.json)。Concord 的 tsnet 使用若干 `github.com/metacubex/` 模块，如 Tailscale 分支。
