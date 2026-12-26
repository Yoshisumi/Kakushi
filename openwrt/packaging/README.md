# OpenWrt 0.2.1-r1 · 双格式打包

从源码完整构建见 [使用说明](../README.md#构建与测试)。`build.sh` 构建静态 Concord 和 Go 管理器、准备 Zashboard 与许可文件，再调用 `package.sh` 并生成两个同名 `.sha256`。已有完整输入时可单独离线打包。

## 目标架构

`KAKUSHI_TARGET` 默认是 `x86_64`。为每个目标分别指定 `OUT`、`SDK`，避免覆盖不同架构的同名 APK。下载 OpenWrt 25.12.6 对应的独立工具链并核对官方 `sha256sums`，将 `SDK` 指向解压后含 `toolchain-*` 或 `staging_dir/toolchain-*` 的目录。使用 Rust 1.100.0 并安装对应目标的标准库。

| KAKUSHI_TARGET | OpenWrt 目标 | 包架构 | Rust 目标 |
| --- | --- | --- | --- |
| `x86_64` | `x86/64` | `x86_64` | `x86_64-unknown-linux-musl` |
| `armv7` | [armsr/armv7](https://downloads.openwrt.org/releases/25.12.6/targets/armsr/armv7/) | `arm_cortex-a15_neon-vfpv4` | `armv7-unknown-linux-musleabihf` |
| `armv8` | [armsr/armv8](https://downloads.openwrt.org/releases/25.12.6/targets/armsr/armv8/) | `aarch64_generic` | `aarch64-unknown-linux-musl` |

用 `opkg print-architecture` 或 `cat /etc/apk/arch` 核对固件接受的包架构。ARMv7 目标要求硬浮点、NEON 和 VFPv4；不要只按 ARM 位数选包或强制忽略架构。单独运行 `package.sh` 时也要指定相同的 `KAKUSHI_TARGET`，并安装 `readelf`。

例如，完成[上游源码准备](../README.md#构建与测试)后，在源码包根目录执行：

```sh
export CONCORD="$PWD/FlClash/concord"
export KAKUSHI_TARGET=armv7  # 或 armv8
export OUT="$PWD/build/openwrt/0.2.1-r1/$KAKUSHI_TARGET"
export SDK=/absolute/path/to/extracted-toolchain
bash openwrt/build.sh
```

ARMv7 的 QuickJS 绑定由 libclang 根据目标工具链头文件生成，Rust `libc` 使用 musl 1.2 的 64 位 `time_t`。保留 `Cargo.lock`，不使用其他 ABI 的预生成绑定。

## 构建机与输入

要求 Linux x86_64、Bash、GNU coreutils、findutils、GNU tar、gzip、util-linux 的 `unshare`、LuCI 的 **`po2lmo`** 和支持 `mkpkg` 的 apk-tools 3。普通用户打包时用 `unshare -Urnm` 将当前用户映射为命名空间内的 root，构建机需允许非特权用户命名空间。

`po2lmo` 是构建机上执行的程序，须位于 `PATH`。可复用 OpenWrt 构建树的 `staging_dir/host/bin/po2lmo`，或从可信 LuCI 源码树的 [modules/luci-base/src](https://github.com/openwrt/luci/blob/master/modules/luci-base/src/Makefile) 构建。使用宿主机 C 编译器，在项目根目录执行：

```sh
LUCI_SRC=/absolute/path/to/luci/modules/luci-base/src
make -C "$LUCI_SRC" po2lmo
export PATH="$LUCI_SRC:$PATH"
command -v po2lmo
```

`APK` 默认为 `apk`，只接受单个可执行文件路径或名称。可用 [Alpine v3.23 x86_64](https://dl-cdn.alpinelinux.org/alpine/v3.23/main/x86_64/) 的 `apk-tools-static-3.0.14-r0.apk` 中的 `sbin/apk.static`，可执行文件 SHA-256 为 `192182497b060aadd2d9b80260dbd04aecb10dba092da424f407e39245167db5`。可用 [Alpine 发布公钥](https://alpinelinux.org/keys/alpine-devel@lists.alpinelinux.org-6165ee59.rsa.pub) 和包内 `sbin/apk.static.SIGN.RSA.sha256.*` 做 `openssl dgst -sha256 -verify` 校验。OpenWrt 25.12.6 x86/64 默认 rootfs 的 `apk-mbedtls` 3.0.5 可用于安装和检查，未编入 `mkpkg`。

`OUT` 必须是已存在的绝对目录，包含 `concord`、`manager`、与 `manager/panel.go` 内置版本及摘要一致的 `zashboard.zip`，以及非空 `licenses/`（仅常规文件和目录）。单独打包前自行核对二进制架构、静态链接、面板摘要及许可清单。

```sh
export OUT=/absolute/path/to/out
export APK=/absolute/path/to/apk.static
bash openwrt/package.sh
```

脚本从 `openwrt/full/` 复制文件系统，安装默认配置副本、可执行文件、面板、许可和 sysupgrade 清单。`openwrt/po/*.po` 转为 `/usr/lib/lua/luci/i18n/kakushi.<语言>.lmo`，语言代码为 `es`、`ru`、`zh-cn` 和 `zh-tw`。输出到 `$OUT`：

| 格式 | 未签名本地包 |
| --- | --- |
| opkg / IPK | `luci-app-kakushi_0.2.1-r1_x86_64.ipk` |
| apk v3 | `luci-app-kakushi-0.2.1-r1.apk` |

IPK 按 OpenWrt 24.10 的 [`scripts/ipkg-build`](https://github.com/openwrt/openwrt/blob/openwrt-24.10/scripts/ipkg-build) 使用 gzip 压缩的 GNU tar，依次包含 `./debian-binary`（`2.0`）、`./data.tar.gz`、`./control.tar.gz`。属主为 `0:0`，`Installed-Size` 按解压后的 data tar 字节数计算。APK 另含 `/lib/apk/packages/` 元数据。时间戳默认 `1797328438`，可用 `SOURCE_DATE_EPOCH` 指定。复现时还需统一输入及工具版本。

`package.sh` 调用 `apk --allow-untrusted verify` 检查 APK 完整性。单独打包后需另行生成两份摘要，通过可信渠道分发，并分别验证两个包的安装、升级和卸载。

## 固件依赖及安装钩子

两种包共享 `package.sh` 的直接依赖：

```text
luci-base rpcd rpcd-mod-ucode procd uci ca-bundle ip-full nftables-json kmod-nft-fib kmod-nft-tproxy kmod-nft-socket kmod-inet-diag kmod-tun kmod-dummy firewall4 curl yq
```

固件需提供匹配自身内核 ABI 的模块、支持 `eval-all` 的 `yq` 和可用的 firewall4。可先使用 `opkg --noaction install /path/to/package.ipk` 或 `apk --allow-untrusted add --simulate /path/to/package.apk` 检查依赖，不要强行忽略依赖。

- **安装与升级：** `start` 创建配置和运行目录，`/etc/kakushi/` 权限为 `0700`，UCI 和 `mixin.yaml` 为 `0600`。初始化时在本机生成控制器和入站认证信息。首次安装启用 init.d，升级保留手动禁用状态。安装脚本刷新 rpcd，若 init.d 已启用则调用 `start`。全新默认值为 `kakushi.config.enabled=0`；启用后由 procd 分别管理核心、面板和按需启动的 TLS 桥接。
- **旧版迁移：** 若 UCI 缺少 `kakushi.config` 节，先保存 `/etc/kakushi/legacy-uci`，再使用 `/usr/share/kakushi/defaults`。仅在原 `/etc/kakushi/profile.yaml` 非空且 `profiles/legacy.yaml` 不存在时复制并选中。升级后检查新默认值和原有文件，尤其是接管范围、面板设备及运行目录资源。
- **防火墙：** 无未提交的 firewall 改动且 `firewall.kakushi` 不存在时，安装脚本添加 fw4 include，供防火墙重载后恢复已接管 TUN 的放行规则。卸载时仅在无待提交改动且路径仍匹配时移除。若跳过，请核对该节。
- **升级与卸载前：** `stop` 请求 init.d 停止服务并撤销接管，仅卸载时禁用开机入口。apk 的维护脚本出错时事务可能继续，先按 [安全回切步骤](../README.md#安全回切与卸载) 核实网络已清理。不要删除 `/var/run/kakushi/network/` 中的清理记录。
- **配置保留：** IPK 的 `conffiles` 登记 `/etc/config/kakushi` 和 `/etc/kakushi/mixin.yaml`；APK 还登记 `/etc/kakushi/`，静态摘要覆盖前两个文件。升级时检查包管理器留下的 `-opkg` 或 `.apk-new` 文件。`packaging/keep` 将 `/etc/kakushi/` 纳入 sysupgrade 备份，其中可能包含订阅、运行配置、证书、私钥和 `zashboard.bundle`。恢复时按需取回用户数据，避免用旧脚本覆盖新版包文件。

## 隔离测试

`kakushi-pair` 由具备写权限的配对 RPC 按需启动，独立于核心服务，无开机监听。升级与卸载先停止该进程。配对测试使用隔离网络、临时 EC 身份和合成配置。可选 Android JVM 联调：使用 Android 0.8.3 debug 的 Kotlin 类目录、Kotlin 标准库、kotlinx-coroutines-core-jvm 与 org.json 组成类路径，执行 `javac -cp "$CP" -d "$CLASSES" openwrt/tests/AndroidPeer.java`，再设置 `KAKUSHI_ANDROID_CP="$CLASSES:$CP"`、`KAKUSHI_JAVA` 为 Java 21 可执行文件的绝对路径。所有类路径均须为绝对路径，测试程序只由下述脚本通过匿名管道调用。

ARM 可先用 QEMU 用户态模拟测试管理器、控制器、HTTP 代理、SOCKS5 UDP 往返和 URL Test 固定策略。例如在仓库根目录运行：

```sh
unshare -Urn sh -ec 'ip link set lo up; python3 -IB openwrt/tests/core-smoke.py "$OUT" qemu-arm -cpu cortex-a15'
```

ARMv8-A 将 `qemu-arm -cpu cortex-a15` 换为 `qemu-aarch64 -cpu cortex-a53`。这项测试只使用回环网络，不加载路由器内核模块。

使用普通 Linux 用户运行 [`full-router.py`](../tests/full-router.py)。宿主机需具备 Python 3、`unshare`、`nsenter`、`mount`、`chroot`、`ip`、`openssl`，允许非特权用户、挂载、PID 和网络命名空间，并提供 veth、nftables、策略路由、TUN 及可用的 `/dev/net/tun`。请使用专用测试环境和合成数据。

分别准备以下两套输入。`ROOTFS` 是对应版本的已解包 x86/64 根文件系统，需具备 LuCI、rpcd/ucode、firewall4 等运行环境；`FIXTURES` 是与该固件及内核匹配的本地软件源，补齐缺失的直接依赖和传递依赖。

| ROOTFS | FIXTURES 目录与索引 |
| --- | --- |
| OpenWrt 24.10.8（opkg） | `base/`、`kmods/`、`packages/` 各放 `Packages`、`Packages.sig` 和所需 IPK。脚本校验签名、逐包匹配索引摘要并安装目录内的 IPK。 |
| OpenWrt 25.12.6（apk） | 根目录、`kmods/`、`packages/` 各放签名的 `packages.adb` 和所需 APK。脚本离线安装 `ip-full` 和指定内核模块，再安装本地包。 |

`OUT` 应保留构建输入 `manager`、`concord`、`zashboard.zip` 供逐字节核对，每种格式只放一个当前版包。升级测试另在 `$OUT/previous/` 放对应格式的一个旧版包。对每套输入分别执行：

```sh
python3 -IB openwrt/tests/full-router.py "$ROOTFS" "$FIXTURES" "$OUT" --package
python3 -IB openwrt/tests/full-router.py "$ROOTFS" "$FIXTURES" "$OUT" --upgrade
```

脚本复制临时 rootfs，使用真实包管理器、ubus、procd、rpcd 和 Concord，模拟 LAN 接口查询并建立最小 fw4 链。检查默认停用、独立转换、暂停启动、面板鉴权与选点、Mixed TLS 和代理认证要求，以及暂停、恢复和卸载后保留原 YAML。热重载用例检查进程和面板保持、无效候选保留旧运行配置、仅改配置时保留接管规则，以及切换接管开关和同步定时任务。双 veth 流量检查采用 **LAN IPv4、TCP/UDP 均走 TUN、本机代理关闭**，通过对端观察到的源地址判断路径。

这里使用宿主机 Linux 内核。默认 Redirect/TUN 组合、TProxy、IPv6、本机代理、真实 DNS 分流、完整 fw4 重载、硬件加速和在线更新需另行验证。升级用例先停用旧版，带业务的在线切换和真实用户配置迁移需单独检查。
