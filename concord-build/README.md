# Kakushi 0.9.0-alpha-r1（34）原生构建与联调

`:app:compileConcord` 和 `:app:compileKakusu` 分别构建 Rust 引擎、FlClash JNI 桥和 Go tsnet 辅助库；`:app:compileProfile` 构建离线配置适配库。`ProfileBridge` 用 `yaml.v3` 转换 mihomo 格式的 YAML。构建和打包均无需 mihomo 源码、可执行文件或动态库。运行边界见[接入说明](../docs/flclash-concord.md)。

## 固定输入与环境

从 Kakushi 根目录执行。Gradle 核对两处 Git HEAD；Android 和 Linux 构建都从固定 Git 对象生成暂存副本，手改上游工作树不会进入这些副本。

| 来源 | 固定提交 | 用途 |
|---|---|---|
| [FlClash 0.9.6](https://github.com/concord-net/FlClash/tree/dc3f620159197a3bfeb99f6d70185266d314de42) | `dc3f620159197a3bfeb99f6d70185266d314de42` | `FlClash/android/core/jni` |
| [Concord](https://github.com/concord-net/concord/tree/1a5fa60285bc2a864a5cd539c55a81f13b31eba0) | `1a5fa60285bc2a864a5cd539c55a81f13b31eba0` | `FlClash/concord` 子模块 |
| Kakusu 0.1.0-alpha-r1 | [源码归档 SHA-256](../tools/kakusu_input.py) | `concord-build/kakusu/` 归档与许可 |

以 Debian 13 x86-64 为例，准备 Git、Python 3.13（含 lzma）、curl、tar、gzip、dpkg-deb、flock、Perl、JDK 21、Go 1.26.12、Android SDK Platform 37.2、Build Tools 37.0.0 和 NDK r29（29.0.14206865）。设置 `JAVA_HOME`、`ANDROID_HOME`，将 Java 和 Go 加入 `PATH`。自定义 NDK 位置用 `ANDROID_NDK_HOME`。

```bash
python3 tools/sources.py
python3 concord-build/prepare.py
```

源码包用第一条命令离线还原上游；普通检出缺少上游且没有随包对象时，改用 `python3 tools/sources.py --fetch`。脚本不会重置现有检出。`prepare.py` 校验并解包 Rust 1.100.0、目标标准库、tsnet 专用 Go 1.27.3 和 Debian 构建工具。`profile/` 仍使用 `PATH` 中的 Go 1.26.12。首次补齐工具、Gradle、Cargo 和 Go 缓存可能需要联网。缓存齐备后，Gradle 的 `--offline` 也会禁用原生构建的模块下载。

## Android 构建

```bash
./gradlew :app:compileProfile :app:compileConcord :app:compileKakusu :app:compileRouteHost
./gradlew :app:assembleDebug :app:assemblePerformance :app:lintDebug
```

组装 APK 会自动执行所需的原生任务。单独排查某个库时也可直接运行脚本，输出目录须为绝对路径：

```bash
bash profile/build.sh "$PWD/app/build/profile/lib"
bash concord-build/build.sh "$PWD/app/build/concord"
bash concord-build/build.sh "$PWD/app/build/kakusu" --kakusu
bash concord-build/route.sh "$PWD/app/build/route/lib"
```

四个 ABI 为 `arm64-v8a`、`armeabi-v7a`、`x86_64`、`x86`，原生最低 API 24。每个 ABI 从 `profile/lib` 同步 `libprofile.so`，从 `concord/lib` 同步 `libconcord.so`、`libcore_jni.so` 和动态加载的 `libconcord_tsnet.so`。`route.sh` 单独构建 Root 模式使用的 `libroute.so`。APK 还包含 AndroidX 的 `libandroidx.graphics.path.so`。Linux 测试库和暂存目录不参与打包。

Kakusu 另提供 `libkakusu.so` 和 `libkakusu_jni.so`。两核共用相同来源、相同 ABI 的 tsnet，APK 只收录一份。若使用独立缓存，设置 `KAKUSHI_KAKUSU_TARGET` 和可选的 `KAKUSHI_KAKUSU_CARGO`，核验依赖时保持一致。

在非 Root 的 Linux 测试环境中设置 `JAVA_HOME` 和 `CC` 后运行 `python3 tools/test-route-host.py`，检查描述符传递、模拟透明选项和分类器。测试不会安装系统路由、加载 eBPF 或调用 `su`。

构建目录保持稳定可复用 Cargo 缓存。`KAKUSHI_CONCORD_TARGET` 可指定独立的绝对路径，核对依赖声明时沿用同一设置。Android 构建把 `SOURCE_DATE_EPOCH` 固定为 Concord 提交时间，避免把依赖资源的解包时间写入原生库。独立复编请从新的 Cargo 目标目录开始，避免复用旧的资源时间戳。默认限制 Cargo、CMake 并行度，关闭发布版 LTO。`performance` 启用 R8、关闭调试，沿用本地调试签名，仅用于本地测量。

## 暂存副本中的改动

- Android 专用 `android-transparent.rs` 和 `stage.py` 接入受限描述符传递、双栈透明 TCP/UDP 监听及 UDP 回包。DNS 同样通过透明套接字接收，按原始目的地址回包，因此无需 `ip6tables` 的 `nat` 表。未启动 Root 助手时这些路径不生效。
- [`stage.py`](stage.py) 为 Android x86 补上 tsnet 的 Go 386 目标并修正环形缓冲区字段对齐。[`jni.py`](jni.py) 映射 `ConcordNative`、`FrameReceiver` 和 `PlatformHost`，缺少必要回调时在启动内核线程前拒绝加载。
- [`guards.py`](guards.py) 在手动或默认成员丢失时拒绝选路，阻止空规则集或部分解析失败的规则集覆盖有效规则；发布前检查内联规则集和主规则所需的 ASN 数据。另为首页增加轻量统计视图，使用量记录只保留可注册域名，清除原始主机字段。
- [`preflight.rs`](preflight.rs) 和 [`preflight-abi.rs`](preflight-abi.rs) 提供 `kakushi_check_profile`。导入、更新及预览时，配置适配库直接加载 `libconcord.so` 或 `libkakusu.so`，在相应的本地句柄上查找校验函数，避免启动 JNI 会话。检查不返回原始错误文本。
- [`fake-mapping.py`](fake-mapping.py) 支持 `dns.fake-ip-disable-mapping`：关闭额外的真实地址映射时保留 Fake IP 地址池和反查。
- [`platform-dns.py`](platform-dns.py) 和 [`platform_dns_android.c`](../native/platform_dns_android.c) 让 `network.update` 将所选上联交给 `system://`。Android 10 起支持原始查询；Android 9 仅支持地址解析，调用方停止等待后系统调用仍可能继续；更早版本使用上联提供的 DNS 地址。

## JVM integration

`python3 tools/test-root-domain.py /path/to/concord --profile /path/to/libprofile.so` 使用 Linux 宿主版 Concord 和配置适配库，验证透明模式下的域名恢复、目标覆写和显式停用。测试使用回环 SOCKS 入口模拟原始 IP 目的地址，两条出站均为本地测试服务。

先完成上面的环境准备。Linux x86-64 联调用子 Shell 隔离 `host-env.sh` 设置的编译器、Go 和库搜索路径。`host-tests` 只补充宿主测试所需的 C++ 头文件。

```bash
python3 concord-build/prepare.py host-tests
(
    set -e
    source tools/host-env.sh
    bash tools/host-concord.sh "$PWD/build/host/concord-lib"
    CARGO_TARGET_DIR="$PWD/build/host/kakusu-target" bash tools/host-concord.sh "$PWD/build/host/concord-lib" --kakusu
)
```

`host-concord.sh` 运行 DNS、代理组和引擎的 `kakushi_` Rust 回归测试，生成 Linux `concord`、JNI 和测试库。`host-tun.py` 仅在宿主调试副本中适配 Unix 数据报套接字对。缺少回调类的负向加载测试预期出现 `JNI error`，应检查脚本退出状态。

回到原 Shell，运行配置适配器测试、构建宿主 JNI，再启动 JVM 联调：

```bash
CGO_ENABLED=0 TEST_NATIVE=1 bash profile/build.sh "$PWD/build/testNative/lib"
HOST_JNI=1 bash profile/build.sh "$PWD/build/host/profile-lib"
export KAKUSHI_HOST_JNI="$PWD/build/host/profile-lib"
export KAKUSHI_CONCORD_JNI="$PWD/build/host/concord-lib"
export KAKUSHI_CONCORD_CHECK="$KAKUSHI_CONCORD_JNI/concord"
export KAKUSHI_KAKUSU_CHECK="$KAKUSHI_CONCORD_JNI/kakusu"
(cd profile && CGO_ENABLED=0 go test -count=1 -mod=readonly ./...)
./gradlew --max-workers=2 :app:testDebugUnitTest --rerun :app:lintDebug
python3 tools/check-concord.py "$KAKUSHI_CONCORD_CHECK" --apply
python3 tools/check-concord.py "$KAKUSHI_KAKUSU_CHECK" --apply
```

`HOST_JNI=1` 由 `profile/build.sh` 加载 `tools/host-jni.sh`。前两个 `KAKUSHI_*` 变量指向 JNI 目录，后两个指向各自的宿主可执行文件。Gradle 在同一 JNI 目录中检测到 `libkakusu.so` 时启用双核测试。缺少输入时相关用例会跳过，需查看报告。联调覆盖配置转换、进程生命周期、提供者、选组、本地认证、模拟 TUN 回调和节点级 UDP 分流。

`check-concord.py` 单独用合成样本运行 `-t --android`，`--apply` 再经 Linux IPC 调用 `config.apply`。逐行查看结果和告警；样本包含预期拒绝项。此工具绕过应用的转换与覆写，不启动引擎或 TUN。

## APK 与分发核验

```bash
python3 tools/verify-apk.py
python3 tools/verify-apk.py --performance app/build/outputs/apk/performance/app-performance.apk
python3 tools/dependency-notices.py --variant debug
python3 tools/dependency-notices.py --variant performance
python3 tools/sources.py --check-archive-inputs
python3 tools/sources.py --archive release/0.8.1/Kakushi-0.8.1-source.tar.gz
```

`verify-apk.py` 核对签名、清单、资源、DEX、许可、原生库清单、Go 构建信息及 ZIP 对齐。低版本升级追加 `--upgrade-from OLD.apk`；同版本覆盖用 `--replace-from OLD.apk`，核对应用 ID、签名、版本号和版本名。脚本逐 ABI 调用 `concord-build/verify.py`，检查架构、16 KiB LOAD 对齐、依赖、API 24 强导入与导出符号。手动检查已解包的单个 ABI 目录时使用：

```bash
python3 concord-build/verify.py "$ABI_DIR" --with-profile
```

`ABI_DIR` 的末级目录名须为 ABI 名。默认只查 Concord 三个库，`--profile-only` 单查配置库，`--with-profile` 合并检查并纳入目录中已有的 AndroidX 路径库。完整 APK 的库清单由 `verify-apk.py` 严格核对。

分发前从干净的上游检出归档，保留对应源码、适配脚本、许可证、Concord 第三方声明和依赖目录。源码包保留 FlClash JNI、许可及必要元数据，Concord 排除 Windows 专用 Wintun DLL。另在干净目录验证还原与重建。安装升级、真机 TUN、网络切换和 16 KiB 页设备运行需另测。
