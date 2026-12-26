# Kakushi for Android 0.8.3

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2026-12-24** · 版本号 `29`

## 新增

- 在「设置 → 代理设置 → 网络 → 路由」中新增「代理 RCS 信息和 VoWiFi 通话的流量」选项。
- 支持在 eBPF 和 TProxy 模式下接管原本可能绕过代理的 RCS 和 VoWiFi 流量，改善部分网络环境下 RCS 显示已连接却无法发送信息的问题。

该选项默认关闭，开启后请重新连接。流量仍遵循分应用代理设置和配置文件中的分流规则。

> [!NOTE]
> 此选项可能同时影响 Android 系统内置的 IKEv2 VPN 连接。

## 安装与升级

| 文件 | 适用设备 | 大小 |
|---|---|---:|
| [`Kakushi-0.8.3-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3-arm.apk) | ARM 32/64 位手机、平板及电视 | 112.91 MiB |
| [`Kakushi-0.8.3-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3-x86.apk) | x86、x86_64 设备及模拟器 | 140.74 MiB |
| [`Kakushi-0.8.3.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3.apk) | 通用版，包含以上四种 ABI | 250.79 MiB |

## 源码

下载[对应版本的源码](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.3.zip)，解压后在项目根目录运行 `python3 tools/sources.py --fetch`，获取指定版本的 FlClash 和 Concord。详见[构建指南](https://github.com/Yoshisumi/Kakushi/blob/v0.8.3/README.md#build-from-source)。

## SHA-256

```text
7dab8695b19a2d76873c2ce6b6d5e9745c724b3043e84a823093adeaa04839ff  Kakushi-0.8.3-arm.apk
cfefd582d0b54e3dd55fd1617b01978019dd80a432ec726c301a92ffe27a7344  Kakushi-0.8.3-x86.apk
8d6e0753bf8eeae15003a980425ecd0ec73609c1142fabfdb920b00ca8dbf42d  Kakushi-0.8.3.apk
```
