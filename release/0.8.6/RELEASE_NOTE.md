# Kakushi for Android 0.8.6

**简体中文** · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2026-12-28** · 版本号 `32`

## 修复手机扫码导入地理数据库时的闪退

请将手机端升级到 **0.8.6**。电视端可继续使用 **0.8.5** 导入地理数据库，无需重新配对。

- 在 0.8.5 中，用手机扫描电视上「从手机导入」生成的一次性二维码后，手机端会在弹出三份数据库的选择窗口时闪退。本版已修复。
- 同时修复了手机缺少地理数据库时，打开来源选择弹窗引发的闪退。

## 远程代理组与工具

- 移除了远程代理组中重复的地球图标，修复了含常见分隔符的正常名称被误隐藏的问题。组合名称中，两边各有图案、带全角括号或特殊空格的写法也能正常显示。
- 如果旧版被控端已隐藏组名，控制端会显示对应编号。要看到此前被误隐藏的正常组名，**Android 控制端和 Android 被控端都需升级到 0.8.6**。
- 调整了「运行工具」中卡片之间的间距，修正了切换工具标签后的页面定位。

## 安装与升级

| 文件 | 适用设备 | 大小 |
|---|---|---:|
| [`Kakushi-0.8.6-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.6/Kakushi-0.8.6-arm.apk) | ARM 32/64 位手机、平板及电视 | 112.95 MiB |
| [`Kakushi-0.8.6-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.6/Kakushi-0.8.6-x86.apk) | x86、x86_64 设备及模拟器 | 140.80 MiB |
| [`Kakushi-0.8.6.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.6/Kakushi-0.8.6.apk) | 通用版，包含以上四种 ABI | 250.85 MiB |

## 源码

下载[标签 `v0.8.6` 的源码](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.6.zip)，解压后在项目根目录运行 `python3 tools/sources.py --fetch`，获取指定版本的 FlClash 和 Concord。详见[构建指南](https://github.com/Yoshisumi/Kakushi/blob/v0.8.6/README.md#build-from-source)。

离线源码包仅在本地保留，不上传到 GitHub Releases。

## SHA-256

```text
cc1bc28ddbf799c47078fb2b64eedfa9f3d1f1ef12da5cb5a2f6cfbb8fd4d796  Kakushi-0.8.6-arm.apk
0cf277fdec6ec8fc9d1f42e2dc4ef388d169c7d31e409fcc050cccd86473cada  Kakushi-0.8.6-x86.apk
a594a3ffa5a90e556e91188e789d57a3ce626a86dc829d444001ddcba526822d  Kakushi-0.8.6.apk
```
