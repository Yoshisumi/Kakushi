# Kakushi 0.8.2

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2026-12-24** · 版本号 `28`

修复了 Google 圈选搜索（Circle to Search with Google）在网络连接闲置一段时间后偶尔提示无法联网的问题。

Kakushi 将代理层的 UDP 会话空闲超时从 60 秒延长至 300 秒，与 TUN 默认值保持一致。可直接覆盖安装，无需修改配置。

## 安装与升级

不确定设备架构时，选通用版 `Kakushi-0.8.2.apk`。

| 文件 | 适用设备 | 大小 |
|---|---|---:|
| [`Kakushi-0.8.2-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-0.8.2-arm.apk) | 大多数手机、平板、电视和电视盒子（ARM 32/64 位） | 112.91 MiB |
| [`Kakushi-0.8.2-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-0.8.2-x86.apk) | x86 设备及 x86、x86_64 模拟器镜像 | 140.74 MiB |
| [`Kakushi-0.8.2.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-0.8.2.apk) | 通用版，包含以上四种 ABI | 250.79 MiB |
| [`Kakushi-source-0.8.2.tar.gz`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-source-0.8.2.tar.gz) | 对应源码，默认构建通用版。双架构打包见[构建指南](https://github.com/Yoshisumi/Kakushi/blob/v0.8.2/README.md#build-from-source) | 12.11 MiB |

## SHA-256

```text
6697fc89ad5be9ba57e14ce02a79aa1482fd2c6e7f336552acdf79a55e2a3db2  Kakushi-0.8.2-arm.apk
1face0be1bdd50648af97f6c5cc3c5d75c81a8c58cf69636bdeb0e7ba04849a3  Kakushi-0.8.2-x86.apk
3c04f9abd205d61618dc2927acd398b8275847d1d59382a846040423b1ff8013  Kakushi-0.8.2.apk
1e4d0146923c87f6f6c2fdcf3b75c4723c6f228a71f038cb74b2b6e17d2739e1  Kakushi-source-0.8.2.tar.gz
```
