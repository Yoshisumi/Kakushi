# Kakushi for OpenWrt 0.2.2-r1

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**预发布版**，适用于使用 firewall4 的 **x86_64 / ARMv7 / ARMv8-A** 路由器。

## 配对设备重连

- 开启远程控制后，断网、切换网络或局域网地址变化时会保留开启状态。网络恢复后自动重试原端口，已授权设备无需重新配对。若直连 IP 已变化，请在控制端更新地址。
- 仅自动刷新状态，不重复执行断线前的操作。手动关闭、撤销授权和五分钟邀请有效期不变。
- LuCI 插件配置页标题改为 **Kakushi for OpenWrt**。

## 下载与升级

- `x86_64` · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_x86_64.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1.apk)
- ARMv7 (`arm_cortex-a15_neon-vfpv4`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_arm_cortex-a15_neon-vfpv4.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1_arm_cortex-a15_neon-vfpv4.apk)
- ARMv8-A (`aarch64_generic`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_aarch64_generic.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1_aarch64_generic.apk)

所有包均未签名，请先核对 SHA-256。升级会短暂中断代理。请备份配置，保留直连路由器的管理通道，停用旧版并确认已撤销流量接管，再按[安装与回切说明](https://github.com/Yoshisumi/Kakushi/blob/openwrt-v0.2.2-r1/openwrt/README.md)操作。升级后如需远程控制，请手动重新开启。

## 验证与源码

**x86_64** · 两个包均通过全新安装和从 `0.2.1-r1` 升级测试。下载并解压[标签 `openwrt-v0.2.2-r1` 的源码](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/openwrt-v0.2.2-r1.tar.gz)，在仓库根目录执行 `python3 -IB tools/sources.py --fetch` 获取固定版本的上游源码。

**ARM** · 四个包均在 QEMU 用户态下通过离线安装与卸载（跳过维护脚本）、HTTP、SOCKS5 UDP 和选点测试。未在 ARM 真机上测试，TUN 和防火墙接管尚未验证。[ARM 构建源码](https://github.com/Yoshisumi/Kakushi/tree/openwrt-v0.2.2-r1/openwrt)。

## SHA-256

```text
4ab8d30eb4f4430699130b651233244032dbbf7a447d745a8c5a44b76d709b69  luci-app-kakushi_0.2.2-r1_x86_64.ipk
58a4af133e73d05f19711c3faa545fc6a81b916d178ccb1728151a2e7ac2bef8  luci-app-kakushi-0.2.2-r1.apk
376e8f9be64d51eb46c580ac374b6c0c4af6835fdfadc57997bed62e549efc03  luci-app-kakushi_0.2.2-r1_arm_cortex-a15_neon-vfpv4.ipk
1e30604e1dc0f50a6c4d610b682470efaa789239fe51e37531ea2d973cacc310  luci-app-kakushi-0.2.2-r1_arm_cortex-a15_neon-vfpv4.apk
974397d18bbf7ae3eb32912e1d64f822dc52384f58b8d2a264722932566a6b19  luci-app-kakushi_0.2.2-r1_aarch64_generic.ipk
fb3c0c950e695f50137d11eb1a031e4fe2c2494c2f21396bf393862ba6fe2a14  luci-app-kakushi-0.2.2-r1_aarch64_generic.apk
```
