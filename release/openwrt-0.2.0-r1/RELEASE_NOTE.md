# Kakushi for OpenWrt 0.2.0-r1

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

这是 Kakushi 的首个 OpenWrt 公开预发布版，适用于使用 **firewall4 的 x86_64 路由器**。在 LuCI「服务 → Kakushi」中管理代理，通过 Zashboard 查看连接、测速和切换节点。

## 下载安装

按固件的包管理器选择一个文件。**这里的 APK 是 OpenWrt 软件包，不是 Android 应用。**

| 包管理器 | 下载 | 隔离测试环境 |
| --- | --- | --- |
| opkg | [luci-app-kakushi_0.2.0-r1_x86_64.ipk](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.0-r1/luci-app-kakushi_0.2.0-r1_x86_64.ipk) | OpenWrt 24.10.8 |
| apk | [luci-app-kakushi-0.2.0-r1.apk](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.0-r1/luci-app-kakushi-0.2.0-r1.apk) | OpenWrt 25.12.6 |

两个安装包均未签名。请先核对 SHA-256，再按[安装与回切说明](https://github.com/Yoshisumi/Kakushi/blob/openwrt-v0.2.0-r1/openwrt/README.md)操作。全新安装默认停用；启用前请确认其他代理已停止接管。升级会短暂中断代理，请先备份配置，保留直连路由器的管理通道。

```text
be2842ff978f965516556bc4be35f420faa64b263d6a45271f32134f2470770d  luci-app-kakushi_0.2.0-r1_x86_64.ipk
32ffe37d217d125d723b07a06f57f9791dda391d259702f9d55664bda241526b  luci-app-kakushi-0.2.0-r1.apk
```

## 用手机管理路由器

- **双向配对**：进入「已配对的设备 → 控制本机」生成配对码，用 Android 版 Kakushi 扫码、粘贴一次性链接或手动输入。也可以从 LuCI 主动配对其他设备。邀请 5 分钟有效，两个方向分别授权。
- **远程控制**：查看连接状态和网速，启动、断开代理或恢复接管，切换模式、配置和节点。暂停接管时，内核和面板继续运行。
- **配置管理**：手机可在代理运行时追加独立 YAML，保留当前配置和连接。停止代理后可编辑、选择、备份和还原支持的配置。
- **局域网与公网**：默认使用 LAN 地址的 TCP `42570`。公网支持 HTTPS WebSocket 反向代理或 TCP 透传，需自行配置入口。只转发配对端口，勿将 LuCI、面板或控制器暴露到公网。

**授权包含访问私密配置和备份的权限。** 请在被控端核对指纹后再允许。停止代理不会关闭远程控制；如需撤销权限，请在被控端取消配对。重启或升级后保留设备记录，需手动重新开启远程控制。

## 验证与源码

两种包均通过全新安装、从 0.1.0-r6 升级和卸载测试。使用 Android 版的 JVM 协议类验证了双向配对、状态读取、配置列表和 WebSocket 上游。手机真机与实际公网反代尚未联调。

[查看源码](https://github.com/Yoshisumi/Kakushi/tree/openwrt-v0.2.0-r1/openwrt) · [构建与测试](https://github.com/Yoshisumi/Kakushi/blob/openwrt-v0.2.0-r1/openwrt/README.md#构建与测试) · [第三方许可](https://github.com/Yoshisumi/Kakushi/blob/openwrt-v0.2.0-r1/openwrt/NOTICE.md)

下载发布页的 Source code 后，在仓库根目录执行 `python3 -IB tools/sources.py --fetch` 获取固定版本的上游源码，再按构建说明操作。
