# Kakushi for Android 0.9.0-alpha-r1

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2027-01-01** · 版本号 `34` · **预发布版**

## 双核切换

手机、平板和电视在断开连接后，可到「设置 → 内核设置」选择 Concord 或 Kakusu。升级后默认使用 Concord；两套内核分别记住手选节点，切换时保留原始配置。

- 仅 Kakusu 内核支持 NaïveProxy 协议。本版内置 Kakusu `0.1.0-alpha-r1`，使用 Rust 网络后端，支持 `naive+https` 和 `naive+quic` 分享链接。
- 用 `udp-proxy` 指定承接 UDP 的节点或代理组，TCP 仍走原节点。设置 `udp: true` 时完全忽略 `udp-proxy`。Concord 会过滤 NaïveProxy；其他依赖 UDP 委派的静态节点会被阻断，请使用 Kakusu。
- 修复切网时尚未发出的 `system://` 查询或重试可能被转交给新网络 DNS 的问题。

## OpenWrt 远控与界面

在「已配对的设备」打开 OpenWrt 的设置。配合 Kakushi for OpenWrt `0.3.0-alpha-r2`，可查看接管方式、暂停或恢复接管，并在停止代理后切换路由器内核。旧版只显示兼容的操作。修改网络设置仍使用 LuCI。

修复分组按钮按下时边缘没有水波纹的问题。按压效果现在覆盖整行，沿用每一行实际的圆角，适配标准和 Nothing 界面。

## 安装与升级

| 文件 | 适用设备 | 大小 |
|---|---|---:|
| [`Kakushi-0.9.0-alpha-r1-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1-arm.apk) | ARM 32/64 位手机、平板及电视 | 185.78 MiB |
| [`Kakushi-0.9.0-alpha-r1-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1-x86.apk) | x86、x86_64 设备及模拟器 | 240.42 MiB |
| [`Kakushi-0.9.0-alpha-r1.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1.apk) | 通用版，包含以上四种 ABI | 423.20 MiB |

## 源码

标签源码已包含 Kakusu 的固定源码归档。

下载[标签 `v0.9.0-alpha-r1` 的源码](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.9.0-alpha-r1.zip)，解压后在项目根目录运行 `python3 tools/sources.py --fetch`，获取指定版本的 FlClash 和 Concord。详见[构建指南](https://github.com/Yoshisumi/Kakushi/blob/v0.9.0-alpha-r1/README.md#build-from-source)。

离线源码包仅在本地保留，不上传到 GitHub Releases。

## SHA-256

```text
8ee60dfdaadafcf9599b4c85f8cde067324b7f7248d851fef1a90841e6512c13  Kakushi-0.9.0-alpha-r1-arm.apk
e92ca5789a79b788d0793b8266e50aadaced4efb1534a26a9a29d6463af4ad75  Kakushi-0.9.0-alpha-r1-x86.apk
b8bbed2d47c2b9658ab92d7fed4b4b6088106f63bf18130f22f2ccca494a0908  Kakushi-0.9.0-alpha-r1.apk
```
