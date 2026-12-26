# Kakushi for Android 0.8.4

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2026-12-26** · 版本号 `30`

## 配对设备重连

- 开启远程控制后，断网、切换网络或局域网地址变化时会保留开启状态。网络恢复后自动重试原端口，已授权设备无需重新配对。若直连 IP 已变化，请在控制端更新地址。
- 仅自动刷新状态，不重复执行断线前的操作。手动关闭、撤销授权和五分钟邀请有效期不变。
- 应用管理中显示 **Kakushi for Android**，手机和电视桌面仍显示 **Kakushi**。

## 安装与升级

| 文件 | 适用设备 | 大小 |
|---|---|---:|
| [`Kakushi-0.8.4-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4-arm.apk) | ARM 32/64 位手机、平板及电视 | 112.93 MiB |
| [`Kakushi-0.8.4-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4-x86.apk) | x86、x86_64 设备及模拟器 | 140.75 MiB |
| [`Kakushi-0.8.4.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4.apk) | 通用版，包含以上四种 ABI | 250.80 MiB |

## 源码

下载[对应版本的源码](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.4.zip)，解压后在项目根目录运行 `python3 tools/sources.py --fetch`，获取指定版本的 FlClash 和 Concord。详见[构建指南](https://github.com/Yoshisumi/Kakushi/blob/v0.8.4/README.md#build-from-source)。

## SHA-256

```text
a09252abba5f8a81aa6b9c0953caa0b66d0acc42eb15c008eaadc4b776682d4b  Kakushi-0.8.4-arm.apk
e4271b65f6ee1b828c4e7932e2ea15c32dfa813e128205fc0df0f8315d78fd22  Kakushi-0.8.4-x86.apk
75a955c1ee446657a44b37f4074261a18183ea4c5c9e92233b6184bffd9cb370  Kakushi-0.8.4.apk
```
