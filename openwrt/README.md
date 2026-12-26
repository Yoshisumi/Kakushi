# Kakushi for OpenWrt（预发布版）

在 LuCI「服务 → Kakushi」管理 Concord，用 Zashboard 选择节点。界面和接管脚本基于 OpenWrt-nikki 适配，沿用系统主题。各架构均使用 Concord。

**全新安装默认停用。启用后，默认策略同时覆盖路由器本机和 LAN，开启 IPv4、IPv6 代理及 DNS 劫持。** 从旧版或 Nikki 迁移时，先保留可直连的管理通道，按下文在暂停状态下试运行。

## 安装

从 [Kakushi for OpenWrt 0.2.2-r1 预发布页](https://github.com/Yoshisumi/Kakushi/releases/tag/openwrt-v0.2.2-r1) 选择与固件匹配的安装包。用 `opkg print-architecture` 或 `cat /etc/apk/arch` 核对包架构。这里的 APK 是 OpenWrt 软件包，不是 Android 应用。

| 包架构 | opkg（IPK） | apk（APK） |
| --- | --- | --- |
| `x86_64` | `luci-app-kakushi_0.2.2-r1_x86_64.ipk` | `luci-app-kakushi-0.2.2-r1.apk` |
| `arm_cortex-a15_neon-vfpv4` | `luci-app-kakushi_0.2.2-r1_arm_cortex-a15_neon-vfpv4.ipk` | `luci-app-kakushi-0.2.2-r1_arm_cortex-a15_neon-vfpv4.apk` |
| `aarch64_generic` | `luci-app-kakushi_0.2.2-r1_aarch64_generic.ipk` | `luci-app-kakushi-0.2.2-r1_aarch64_generic.apk` |

ARMv7 和 ARMv8-A 仅在 QEMU 用户态下测试过：OpenWrt 24.10.8 和 25.12.6 的离线包安装与卸载（跳过维护脚本）、HTTP 代理、SOCKS5 UDP 和 URL Test 选点。尚未在 ARM 真机验证启动、TUN、防火墙接管及吞吐。包架构不匹配时不要强制安装。

要求 firewall4、可用的 LuCI 和匹配固件内核 ABI 的软件源。先检查架构、可写存储、临时空间及[依赖和模拟安装方法](packaging/README.md)。派生固件尤其需要核对内核模块和 `yq`，缺包时先修复软件源。安装前处理好尚未提交的防火墙改动。升级或重装前先按下节第 1 步备份，停用旧版 Kakushi 并确认接管已撤销。

将安装包复制到路由器 `/tmp`，只执行对应的一组命令。安装包均未签名。**以下示例为 x86_64；ARM 用户请同时替换文件名和预发布页中对应的 SHA-256。**

```sh
# opkg
cd /tmp
pkg=luci-app-kakushi_0.2.2-r1_x86_64.ipk
echo "4ab8d30eb4f4430699130b651233244032dbbf7a447d745a8c5a44b76d709b69  $pkg" | sha256sum -c - &&
    opkg update && opkg install "/tmp/$pkg"
```

```sh
# apk：仅对本次安装的未签名本地包使用 --allow-untrusted
cd /tmp
pkg=luci-app-kakushi-0.2.2-r1.apk
echo "58a4af133e73d05f19711c3faa545fc6a81b916d178ccb1728151a2e7ac2bef8  $pkg" | sha256sum -c - &&
    apk update && apk add --allow-untrusted "/tmp/$pkg"
```

安装脚本刷新 rpcd 和 LuCI 索引，必要时重新登录。首次安装启用 init.d 开机入口；`kakushi.config.enabled=0` 时不启动 Concord。重装时若保留了已启用的新格式配置，安装脚本可能直接启动服务。

## 迁移与首次接管

1. **保留回切条件。** 备份 `/etc/config/kakushi`、`/etc/kakushi/` 和原代理配置，记录原服务的启用状态、接口、端口及策略路由。在新配置确认可用前保留原软件和数据。配置、订阅、面板链接和备份可能含凭据，只交给可信管理员。
2. **选择原配置。** 在「配置文件」上传可信的 Mihomo/Clash `.yaml` 或 `.yml`，也可添加订阅。在「插件配置」选择对应文件或订阅，暂时保持停用，保存并应用。
   - 旧版 Kakushi：安装脚本检测到旧 UCI 缺少 `config` 节时，将其备份到 `/etc/kakushi/legacy-uci` 并换用停用状态的新默认值。若旧 `profile.yaml` 非空且目标不存在，会复制为 `profiles/legacy.yaml` 并选中。核对选项和面板设备，原文件仍保留。
   - Nikki：「从 Nikki 导入」经确认后将本机 Nikki 当前选中的原文件或已下载的订阅副本复制为 `/etc/kakushi/profiles/nikki-import.yaml`，覆盖同名副本。需手动选中。混入、访问控制、订阅设置、证书和数据库需另行配置。导入不切换服务。
3. **核对网络和监听。** 在「混入配置」检查入站、认证、DNS 和 TUN；在「代理配置」确认接管范围、访问控制和路由资源。仅需 LAN 时关闭路由器本机代理。面板的「局域网设备」填写有私有 IPv4 的设备名（默认 `br-lan`）；LAN 接管选择逻辑接口（默认 `lan`）。修改面板设备后重启服务。
4. **校验并暂停启动。** 停用原代理的自动启动与接管，确认其端口、规则和路由已释放。以下命令适用于已选好配置且 Kakushi 尚未运行的情况。先校验，再设置本次开机的暂停标记，最后启用服务；任一步失败就停下排查。

   ```sh
   /etc/init.d/kakushi check_profile &&
   /etc/init.d/kakushi pause &&
   uci set kakushi.config.enabled=1 &&
   uci commit kakushi &&
   /etc/init.d/kakushi start
   ubus call luci.kakushi state
   ```

5. **验证后接管。** 确认 `running=true`、`paused=true`、`active=false`，打开面板检查节点。暂停期间显式代理、DNS 等监听仍可能开放，先检查防火墙和认证。**试运行期间避免重启路由器，重启会清除暂停标记。** 准备好后点「恢复接管」或执行 `/etc/init.d/kakushi resume`，再次查询状态。按所选范围分别验证 LAN、本机、DNS、TCP/UDP、IPv4/IPv6 和管理通道。`active` 反映服务标记，实际转发需用新连接验证。

## 日常管理

- **暂停接管**撤销 Kakushi 的透明代理和 DNS 规则、策略路由及相关 fw4 放行项，保留 Concord、面板和显式监听。已有连接可能需要重连，使用 Fake IP 的客户端可能需要刷新 DNS 缓存。暂停标记在 `/var/run/kakushi/paused`，停止后再启动仍可保留，路由器重启后失效。长期停用请关闭「启用」并保存应用。
- **热重载**重新生成候选配置并交给运行中的 Concord，成功时保留进程和暂停状态，并同步定时任务。未暂停时按当前接管开关刷新网络策略。校验失败保留旧运行配置；控制器提交异常时尝试回滚，后续就绪检查或网络刷新失败时尝试暂停。出现错误请核对状态和日志，源文件及订阅缓存要单独恢复。变更 TLS 桥接监听、面板设备或进程资源限制时使用「重启服务」。
- **编辑器**的「保存」只写文件，「保存并应用」写入后热重载当前选中的配置。优先编辑原文件或 `/etc/kakushi/mixin.yaml`，`/etc/kakushi/run/config.yaml` 会在启动或重载时重新生成。普通模式依次合并原配置、启用的混入文件和 UCI 混入项。「仅核心」跳过混入和网络接管，仍执行 Concord 转换与校验。
- **订阅**支持 HTTP(S)、自定义请求头、流量与到期信息，建议使用 HTTPS。带自定义请求头时仅跟随同源重定向，最多五次。默认远程优先，生成配置时尝试更新，失败时可沿用已有非空缓存；本地优先时仅在缺少缓存时下载。手动更新缓存后可热重载。下载内容须有 `proxies` 或 `proxy-providers`，下载成功后仍需通过运行配置校验。
- **日志**位于 `/var/log/kakushi/`，核心日志只记录分类后的警告和错误。默认停止时清空插件和核心日志，排障时先在本地检查。定时重启和按大小清理日志依赖系统 cron。

### 已配对的设备

在 LuCI「服务 → Kakushi → 已配对的设备」操作，需要写入权限。请通过可信的管理网络和 HTTPS 访问 LuCI，保持设备时间正确。

- **控制本机**：点「生成配对码」，用 Android 版 Kakushi 扫码、粘贴一次性链接，或手动输入地址、指纹和 8 位验证码。邀请仅可使用一次，5 分钟有效，输错 5 次作废。收到请求后，在 60 秒内核对请求设备的指纹，确认后点「允许」。完整授权包含私密配置和备份，仅授予可信设备。
- **控制其他设备**：在对方设备生成配对码，在 LuCI 粘贴一次性链接或手动输入，回到对方设备核对指纹并允许。可查看状态、连接、断开、恢复、切换模式、配置和节点。两个方向分别授权，最多保存 32 条记录。撤销控制权限时在**被控端**取消配对。
- **局域网**：默认监听所选 LAN 接口的私有 IPv4 地址，TCP `42570`，仅接受同子网直连。**公网**：打开「使用公网地址」，填写 `https://example.org/kakushi`（反向代理需将该路径的 WebSocket Upgrade 转发至 `http://LAN地址:42570`，保留 Host，关闭缓存，留足超时）或 `tcp://example.org:42570`（原样透传 TCP）。两者都保留端到端双向 TLS。公网入口及防火墙由管理员配置，切勿将 LuCI、Zashboard 或控制器作为配对入口。
- **配对后**：允许控制开关同时作用于所有已授权的控制端。暂停或停止代理时配对服务仍可用。断网或 LAN 地址变化时保留开启状态，网络恢复后自动重试原端口，无需重新配对。直连地址变动时在控制端更新地址。同次开机中配对进程异常退出时，procd 可按原授权和端口恢复监听。关闭控制开关会中止本机入站会话；重启或升级后需重新开启。身份和授权在 `/etc/kakushi/devices/`，妥善保护系统备份，勿将同一设备身份复制给其他路由器。
- **手机管理路由器**：运行中可追加独立 YAML，停止后可切换、编辑、备份和还原适用的配置。为保护路由器，上传仅接受受支持的代理和路由字段，不能包含脚本、本机文件路径、额外监听或私钥。涉及共享资源、订阅设置、系统权限和路由器特有选项时请在 LuCI 操作。

### 接管与兼容性

| 项目 | 行为与限制 |
| --- | --- |
| 透明代理 | TCP 可选 Redirect（默认）、TProxy、TUN；UDP 可选 TProxy、TUN（默认）。本机可按用户、组、cgroup 控制，LAN 可按 IP、MAC 控制。可配置保留地址、目标端口、DSCP、fwmark 和中国大陆地址绕过。 |
| DNS | 默认将匹配的 TCP/UDP 53 重定向到 Concord DNS（默认 `[::]:1053`），混入默认使用 Fake IP。检查上游解析、局域网域名及绕过规则。 |
| 监听 | 混入默认 HTTP `8080`、SOCKS `1080`、Mixed `7890`、Redirect `7891`、TProxy `7892`。默认允许 LAN，安装时生成认证信息。原配置还可增加监听，禁止向不可信网络开放。 |
| 防火墙与路由 | 使用 `inet kakushi`；TUN 在 `inet fw4` 中增加带标记的放行规则。TProxy 默认表 `80`、优先级 `1024`、标记 `0x80/0xff`；TUN 对应 `81`、`1025`、`0x81/0xff`。遇到已有 Nikki/Kakushi 表或策略冲突会拒绝接管。 |
| 系统条件 | 本机代理需要可用的 `net_cls` 或匹配 procd 服务路径的 cgroup v2。TProxy 可能临时关闭对应的桥接 netfilter 开关，清理时按记录恢复。硬件加速、厂商防火墙和其他策略路由可能影响转发。 |
| TUN 与 UDP | 只支持一个采用主规则的 TUN，设备固定为 `kakushi`，路由由插件安装。OpenWrt 构建将 Concord 默认 UDP 会话空闲时间改为 300 秒，`tun.udp-timeout` 独立。 |
| 配置与资源 | Nikki 导入和订阅下载各限 16 MiB；运行转换的输入和输出各限 10 MiB。provider 路径须位于 `/etc/kakushi/run/` 内。按需在此准备 `geoip.metadb`、`GeoSite.dat`、`ASN.mmdb`；DNS 策略也可能依赖 GeoSite。GeoIP 使用 MMDB。 |
| TLS 入站 | 可桥接一个私有 IPv4 上的 TCP `mixed`、`http` 或 `socks` 监听，Mixed/SOCKS 需显式关闭 UDP，必须有全局认证。桥接到 `127.0.0.1:19133`，不支持独立用户、免认证网段、LAN 地址名单、客户端证书认证、ECH 或 REALITY。证书与私钥须为运行目录内的常规文件，各至多 1 MiB。 |

运行配置按固定版 Concord（`1a5fa60`）支持的字段转换，部分 Mihomo 选项仅保留界面兼容性。未包含 Tailscale 辅助库。`/etc/nikki/run/` 下的 provider 和桥接证书路径会映射到 Kakushi 运行目录，请独立准备文件，避免共享可写缓存。`check_profile` 始终执行转换和 `-t` 校验；默认开启的「检查配置文件」还会预检转换前的混入结果。实际监听、数据文件、控制器和转发还需启动后验证。

单独导出精简配置可用 `/usr/libexec/kakushi/manager convert /path/input.yaml /path/new.yaml`。输入至多 1 MiB，输出至多 4 MiB，目标须不存在。此命令仅保留路由等字段，使用回环 Mixed 端口 `7890`，provider 限 `http` 和 `inline`。验证插件实际混入结果请用 `check_profile`。

### Zashboard

自 r6 起新装和升级均使用 TCP `9090`。面板只绑定所选 LAN 的 IPv4 地址，Concord 控制器只绑定 `127.0.0.1:9090`，两者各自认证。升级前确认端口空闲，升级后刷新 LuCI，再点「打开面板」。仅在可信局域网使用，勿分享带授权信息的链接。面板可查看状态、连接、流量和日志，选择代理组节点并测速。内核升级和控制器配置修改接口仍受限。

默认仅手动选择组（Selector）可选节点。在 LuCI「服务 → Kakushi → 插件配置」中开启「允许手动指定 URL Test 节点」后，可在面板固定或解除固定。更改开关并保存应用会重启 Kakushi，关闭后 URL Test 恢复自动选择。节点和组测速支持 Zashboard 默认的 `https://www.gstatic.com/generate_204`、IPv6 测试地址和 `http://cp.cloudflare.com/generate_204` 等[固定地址](manager/panel_probe.go)，超时范围为 1–32767 毫秒。其他自定义地址会返回 HTTP 400。测整组时由面板逐个测试成员；Fallback 组仍按内核健康状态切换失效节点。跨订阅同名且无法确定归属的成员会跳过，可在对应提供者下单独测速。整个订阅提供者的健康检查沿用该提供者的配置。

内置 `v3.30.0`。LuCI「更新面板」从 Zashboard 官方 GitHub 最新发行获取 `dist-no-fonts.zip`，核对摘要和目录结构后替换 `/etc/kakushi/zashboard.bundle`，通知 procd 重启面板。随后从 LuCI 重新打开。也可在核验来源后离线安装含 `dist/index.html` 的兼容 ZIP：

```sh
/usr/libexec/kakushi/manager install-panel /tmp/dist-no-fonts.zip '替换为可信来源提供的64位SHA256'
```

离线命令只更新磁盘副本，运行中的面板需在下次启动时加载。

## 安全回切与卸载

需要恢复原服务时，先撤销接管，再停掉 Kakushi 释放监听端口。暂停本身仍保留监听。以下命令同时关闭后续自动启动 Concord 的配置开关：

```sh
uci set kakushi.config.enabled=0 &&
uci commit kakushi &&
/etc/init.d/kakushi pause &&
/etc/init.d/kakushi stop
ubus call luci.kakushi state
nft list tables
ip -4 rule show
ip -6 rule show
```

确认 `running=false`、`active=false`，`inet kakushi`、fw4 中的 `kakushi:` 放行规则及对应策略规则、路由已撤销，端口已释放。若清理报错，保留 `/var/run/kakushi/network/`，核对资源归属后重试 `stop`；不要清空全局 nftables 或路由表。确认无冲突后再按原状态恢复 Nikki 等服务，刷新客户端 DNS 并复查连通性。

需要卸载时，完成上述检查后执行 `opkg remove luci-app-kakushi` 或 `apk del luci-app-kakushi`。用户导入的数据和独立更新的面板可能仍留在 `/etc/kakushi/`，该目录也列入 sysupgrade 备份。妥善保护配置和备份。

## 构建与测试

在 Linux x86_64 构建机的源码包根目录执行。需要 Python 3.11+、Git、curl、Go 1.26、Rust 1.100.0（含 `x86_64-unknown-linux-musl` 标准库）、CMake、Clang/libclang、Perl、GNU 构建工具、`file`、`readelf` 和 [打包工具（含 po2lmo、apk.static）](packaging/README.md)。使用 [OpenWrt 25.12.6 工具链](https://downloads.openwrt.org/releases/25.12.6/targets/x86/64/) `openwrt-toolchain-25.12.6-x86-64_gcc-14.3.0_musl.Linux-x86_64.tar.zst`，SHA-256 `d918ba1e9c3c18637a0b2ff1e687d8bce7018f37b30214b1a8b22b8713c7d010`。

以下以 x86_64 为例。ARM 构建需使用包含 `openwrt/target.sh` 的源码，按[目标架构](packaging/README.md#目标架构)选择工具链和 Rust 标准库，设置 `KAKUSHI_TARGET=armv7` 或 `KAKUSHI_TARGET=armv8`，并为各自指定独立的 `OUT` 目录。

从 GitHub 克隆仓库或下载标签源码后，先在仓库根目录执行 `python3 -IB tools/sources.py --fetch` 获取固定的上游源码。已含 `upstream/concord.pack` 的离线源码包可跳过此步。

```sh
python3 -IB openwrt/source.py
export CONCORD="$PWD/FlClash/concord"
export OUT="$PWD/build/openwrt/0.2.2-r1"
export SDK=/absolute/path/to/extracted-toolchain
export APK=/absolute/path/to/apk.static
command -v po2lmo && bash openwrt/build.sh
```

`SDK` 下应有 `staging_dir/toolchain-x86_64_gcc-14.3.0_musl`。首次构建需要下载 Cargo、Go 模块、CA 证书和面板等输入。构建脚本在临时快照上应用 UDP 和选点策略补丁，`core-pin/` 缓存不匹配时请换新 `OUT`。`build.sh` 生成两个包和各自的 `.sha256`。许可见 [NOTICE](NOTICE.md) 和 `/usr/share/kakushi/licenses/`。

```sh
node openwrt/tests/full-ui.js
node openwrt/tests/devices-ui.js
(cd openwrt/manager && go vet ./... && go test -count=1 ./...)
python3 -IB openwrt/tests/full-router.py ROOTFS FIXTURES "$OUT" --package
python3 -IB openwrt/tests/full-router.py ROOTFS FIXTURES "$OUT" --upgrade
python3 -IB openwrt/source.py --archive /absolute/path/to/new-source.tar.gz
```

`full-ui.js` 和 `devices-ui.js` 用模拟 LuCI/RPC 检查界面。`full-router.py` 需分别准备两种 rootfs 和离线依赖，逐一测试全新安装与升级。环境、覆盖范围和限制见 [打包与隔离测试](packaging/README.md#隔离测试)。
