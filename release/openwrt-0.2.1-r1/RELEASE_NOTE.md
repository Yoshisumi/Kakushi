# Kakushi for OpenWrt 0.2.1-r1

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**预发布版**，适用于使用 firewall4 的 **x86_64 / ARMv7 / ARMv8-A** 路由器。

## URL Test 节点选择

- LuCI「服务 → Kakushi → 插件配置」新增「允许手动指定 URL Test 节点」，**默认关闭**。开启后可在 Zashboard 固定或解除固定，自动健康检查继续运行。
- 更改开关并点击「保存并应用」后，Kakushi 会自动重启。关闭时会清除当前配置中 URL Test 组的固定记录，恢复自动选择，保留手动组（Selector）的选择。重新开启不会恢复旧的固定记录。

## 下载与升级

- `x86_64` · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_x86_64.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1.apk)
- ARMv7 (`arm_cortex-a15_neon-vfpv4`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_arm_cortex-a15_neon-vfpv4.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1_arm_cortex-a15_neon-vfpv4.apk)
- ARMv8-A (`aarch64_generic`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_aarch64_generic.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1_aarch64_generic.apk)

所有包均未签名，请先核对 SHA-256。升级会短暂中断代理。请备份配置，保留直连路由器的管理通道，停用旧版并确认已撤销流量接管，再按[安装与回切说明](https://github.com/Yoshisumi/Kakushi/blob/82b35d06118bf3819895d6d8d1c1ec22f9cd56f4/openwrt/README.md)操作。升级后如需远程控制，请手动重新开启。

## 验证与源码

**x86_64** · 两个包均通过全新安装和从 `0.2.0-r1` 升级测试。下载并解压[标签 `openwrt-v0.2.1-r1` 的源码](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/openwrt-v0.2.1-r1.tar.gz)，在仓库根目录执行 `python3 -IB tools/sources.py --fetch` 获取固定版本的上游源码。

**ARM** · 四个包均在 QEMU 用户态下通过离线安装与卸载（跳过维护脚本）、HTTP、SOCKS5 UDP 和选点测试。未在 ARM 真机上测试，TUN 和防火墙接管尚未验证。[ARM 构建源码](https://github.com/Yoshisumi/Kakushi/tree/82b35d06118bf3819895d6d8d1c1ec22f9cd56f4/openwrt)。

## SHA-256

```text
df241d0d61b69940dfcd2da144ed8f28a3c942634466c9b1104d824eb4815f04  luci-app-kakushi_0.2.1-r1_x86_64.ipk
65cd6788a3c403e26cedf1c5c290b682b17b6302b40d50e4bd62539f07f56bd4  luci-app-kakushi-0.2.1-r1.apk
a86aba863bacd644a709784d47988650ce7541285ffd63c5ed4fddb088b95ab7  luci-app-kakushi_0.2.1-r1_arm_cortex-a15_neon-vfpv4.ipk
20fd1898ea978455d0f50101082050e9492065aa8149f80df7379816fe8c7042  luci-app-kakushi-0.2.1-r1_arm_cortex-a15_neon-vfpv4.apk
d9abb51d52821a3422c694c47de150956fee9baec0ffbc2237b5371493eb177e  luci-app-kakushi_0.2.1-r1_aarch64_generic.ipk
8ce3bc77cb7ad62d8c3e386531686042d8ee4ef751847ee423407c3741846671  luci-app-kakushi-0.2.1-r1_aarch64_generic.apk
```
