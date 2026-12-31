# Kakushi for Android 0.8.7

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2026-12-28** · 版本号 `33`

## 地理数据库下载

如果原来的 jsDelivr 备用源无法连接，可以在「设置 → 地理数据库」中改选 **jsDelivr (Cloudflare)**。手机和平板点「下载全部」或「更新全部」，电视点「选择地理数据库来源」。也可以继续使用 GitHub。两个镜像的缓存可能晚于 GitHub。

- 连接中断、读取超时或检测到文件截断时，会在单个文件的 120 秒时限内向同一来源最多重试一次。只在你手动选择时切换来源。
- 下载失败会列出文件名和原因。成功更新的文件会保留，未能更新的文件如有旧版则继续使用。在同一窗口重试或换源时只补未完成的文件。至少一份库校验并保存成功后，才会记住新来源。
- 手机和平板可以从文件补齐缺少的库。电视可选「从手机导入」，用手机扫码、核对文件后点「发送三份数据库」。电视等待扫码期间，自动更新不会占用这次导入。
- 手动导入全局库后，如需自动更新，请重新选择在线来源并成功下载。自动更新仅在代理已连接、未暂停且 Android 将网络判定为非计费网络时运行。

## 手机、平板与电视界面

- 修复远程配置导入时「发送手机上的配置」「选择 YAML 文件」「HTTPS 订阅」三个选项紧贴的问题。统一独立卡片之间的间距，保留同组设置行的紧凑排列。
- 改善分屏、横屏和大字体下的弹窗、输入框和扫码取景框布局。电视上同排节点卡片对齐，超长内容可用方向键逐段阅读。修复滚动时可能误触屏幕外选项的问题。
- 修复旋转屏幕后部分编辑草稿丢失、远程批量操作计数回退，以及主动停止后误报启动失败的问题。Android 17 上，从系统设置返回或切回分屏窗口时会重新检查本地网络权限。

## 安装与升级

| 文件 | 适用设备 | 大小 |
|---|---|---:|
| [`Kakushi-0.8.7-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.7/Kakushi-0.8.7-arm.apk) | ARM 32/64 位手机、平板及电视 | 112.99 MiB |
| [`Kakushi-0.8.7-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.7/Kakushi-0.8.7-x86.apk) | x86、x86_64 设备及模拟器 | 140.84 MiB |
| [`Kakushi-0.8.7.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.7/Kakushi-0.8.7.apk) | 通用版，包含以上四种 ABI | 250.88 MiB |

## 源码

下载[标签 `v0.8.7` 的源码](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.7.zip)，解压后在项目根目录运行 `python3 tools/sources.py --fetch`，获取指定版本的 FlClash 和 Concord。详见[构建指南](https://github.com/Yoshisumi/Kakushi/blob/v0.8.7/README.md#build-from-source)。

离线源码包仅在本地保留，不上传到 GitHub Releases。

## SHA-256

```text
a70451f08f27fd708d7a55ae2a8f0fe362a24df2b89c9eeefdb63d73302a1531  Kakushi-0.8.7-arm.apk
6bf8b0cdbd37f1b0abe65efa424e57880fdc780488e8571954c6c7d806a6fdff  Kakushi-0.8.7-x86.apk
7bc2de5559db29daee6866a2d946f9a3dd4193cd7931f7fb7f6f6ac279de7b44  Kakushi-0.8.7.apk
```
