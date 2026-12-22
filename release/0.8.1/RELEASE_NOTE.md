# Kakushi 0.8.1

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2026-12-22** · 版本号 `27`

## 改善 Root 模式下的 Wi-Fi 连接

在部分 Wi-Fi 网络中，系统 DNS 可能返回错误的 IP 地址，导致浏览器能正常打开网页，X（Twitter）、ChatGPT 等应用却偶尔连不上。现在，Kakushi 可以从 TLS 或 QUIC 握手中识别目标域名，按域名匹配规则并建立连接。

- **何时生效：** 使用 eBPF 或 TProxy 并开启 DNS 劫持时，若配置文件和覆写设置均未指定协议嗅探开关，Kakushi 会默认在 `443`、`8443` 端口尝试恢复域名。
- **设置优先级：** 已明确启用或停用的嗅探设置继续生效。VPN Service 和仅使用本机代理端口时的默认行为不变。
- **配置预览：** 更改网络接管方式或 DNS 劫持设置后，「覆写后的设置」会同步刷新嗅探状态。

## 安装与升级

**从 0.8.0 升级可直接覆盖安装，无需重置嗅探设置。** 大多数手机选 ARM 版，不确定设备架构时选通用版。

| 文件 | 适用设备 | 大小 |
|---|---|---:|
| [`Kakushi-0.8.1-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.1/Kakushi-0.8.1-arm.apk) | 大多数手机、平板、电视和电视盒子（ARM 32/64 位） | 112.91 MiB |
| [`Kakushi-0.8.1-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.1/Kakushi-0.8.1-x86.apk) | x86 设备及 x86、x86_64 模拟器镜像 | 140.74 MiB |
| [`Kakushi-0.8.1.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.1/Kakushi-0.8.1.apk) | 通用版，包含以上四种 ABI | 250.79 MiB |
| [`Kakushi-0.8.1-source.tar.gz`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.1/Kakushi-0.8.1-source.tar.gz) | 对应源码，默认构建通用版。双架构打包见[构建指南](https://github.com/Yoshisumi/Kakushi/blob/v0.8.1/README.md#build-from-source) | 12.11 MiB |

## SHA-256

```text
cb2ea1895c576fa42d2ef00e6d98f72ed6c7c91d3369d663788ce8dacaff7605  Kakushi-0.8.1-arm.apk
149f34f4028f746793cdf50d409146baf403914f71163b88a49c6d61295db815  Kakushi-0.8.1-x86.apk
9b1a6c777fa6035dfa75ba51ad1e85d8192b74d30aa82a34bb02ebe079405e76  Kakushi-0.8.1.apk
6fce6b50481cb184f819dd8fcae836c18a43a596c2c0cbc24472872bb10d3451  Kakushi-0.8.1-source.tar.gz
```
