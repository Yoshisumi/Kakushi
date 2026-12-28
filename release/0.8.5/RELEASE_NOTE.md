# Kakushi for Android 0.8.5

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2026-12-27** · 版本号 `31`

## 地理数据库下载与更新

- 首次打开时如缺少地理数据库，Kakushi 会提示选择来源。从首页连接时，先下载或导入缺失的数据库，再启动代理。
- 手动选择 **GitHub** 或 **jsDelivr**。下载失败后可重试、换源或手动导入，Kakushi 不会自动切换来源。手机和平板可点「从文件导入」，为每份数据库选择本地文件。
- 自动更新默认关闭。开启后，仅在已选择在线源、代理已连接且未暂停、设备接入非计费网络时运行。手动导入后，如需恢复自动更新，请重新选择在线源。

## 从手机向电视发送数据库

请将手机和电视上的 Kakushi 都升级到 **0.8.5 或更高版本**，并将两台设备接入同一局域网。

- 在电视上选择「从手机导入」。屏幕上的一次性二维码有效期为 5 分钟。
- 在手机上打开「已配对的设备」，点「+」，选择「控制其他设备 → 扫码」，扫描电视上的二维码。
- 核对 `GeoSite.dat`、`Country.mmdb` 和 `ASN.mmdb`。可使用手机已有的数据库，也可逐项选择文件。点「发送三份数据库」将它们传到电视。此次导入不会建立配对，也不会授予设备管理权限。

## 安装与升级

| 文件 | 适用设备 | 大小 |
|---|---|---:|
| [`Kakushi-0.8.5-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.5/Kakushi-0.8.5-arm.apk) | ARM 32/64 位手机、平板及电视 | 112.95 MiB |
| [`Kakushi-0.8.5-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.5/Kakushi-0.8.5-x86.apk) | x86、x86_64 设备及模拟器 | 140.80 MiB |
| [`Kakushi-0.8.5.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.5/Kakushi-0.8.5.apk) | 通用版，包含以上四种 ABI | 250.85 MiB |

## 源码

下载[标签 `v0.8.5` 的源码](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.5.zip)，解压后在项目根目录运行 `python3 tools/sources.py --fetch`，获取指定版本的 FlClash 和 Concord。详见[构建指南](https://github.com/Yoshisumi/Kakushi/blob/v0.8.5/README.md#build-from-source)。

离线源码包仅在本地保留，不上传到 GitHub Releases。

## SHA-256

```text
47876915b64f055421826058e2c56e5ed82dcbacef56b3497bcf0f10d9886e9e  Kakushi-0.8.5-arm.apk
9f73001717547d90de752e7b1e85366a0260df4b0e8afb94ea1f36c8b83fef50  Kakushi-0.8.5-x86.apk
0d71518e077c7a0925b3b40b507a052ef173d80fa402c3693c43eca56821358d  Kakushi-0.8.5.apk
```
