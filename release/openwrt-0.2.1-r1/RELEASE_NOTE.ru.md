# Kakushi for OpenWrt 0.2.1-r1

[简体中文](RELEASE_NOTE.md) · **Русский** · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**Предварительный выпуск** для маршрутизаторов **x86_64 / ARMv7 / ARMv8-A** с firewall4.

## Выбор узла в группах URL Test

- В LuCI в разделе «Службы → Kakushi → Настройки плагина» появилась опция «Разрешить ручной выбор узла в группах URL Test». **По умолчанию она отключена.** Включите её, чтобы закреплять узлы и снимать закрепление в Zashboard. Автоматические проверки доступности продолжатся.
- После изменения опции нажмите «Сохранить и применить». Kakushi автоматически перезапустится. При отключении опции все закрепления в группах URL Test текущего профиля сбрасываются, и выбор снова становится автоматическим. Выбор в ручных группах (Selector) сохраняется. Повторное включение не восстанавливает прежние закрепления.

## Загрузка и обновление

- `x86_64` · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_x86_64.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1.apk)
- ARMv7 (`arm_cortex-a15_neon-vfpv4`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_arm_cortex-a15_neon-vfpv4.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1_arm_cortex-a15_neon-vfpv4.apk)
- ARMv8-A (`aarch64_generic`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_aarch64_generic.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1_aarch64_generic.apk)

Все пакеты без подписи. Сверьте SHA-256. При обновлении работа прокси ненадолго прервётся. Сохраните резервную копию настроек, обеспечьте прямой доступ к маршрутизатору, отключите старую версию и убедитесь, что перехват трафика прекращён. Следуйте [инструкции по установке и откату](https://github.com/Yoshisumi/Kakushi/blob/82b35d06118bf3819895d6d8d1c1ec22f9cd56f4/openwrt/README.md). После обновления при необходимости снова включите удалённое управление вручную.

## Проверки и исходный код

**x86_64** · Для обоих пакетов проверены чистая установка и обновление с `0.2.0-r1`. Скачайте и распакуйте [исходный код по тегу `openwrt-v0.2.1-r1`](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/openwrt-v0.2.1-r1.tar.gz). В корне проекта выполните `python3 -IB tools/sources.py --fetch`, чтобы получить исходный код зависимостей зафиксированных версий.

**ARM** · В пользовательском режиме QEMU все четыре пакета прошли проверку автономной установки и удаления (без запуска скриптов обслуживания), HTTP, SOCKS5 UDP и выбора узла. На физических устройствах ARM тесты не проводились. Работа TUN и перехват трафика через межсетевой экран не проверялись. [Исходный код сборок ARM](https://github.com/Yoshisumi/Kakushi/tree/82b35d06118bf3819895d6d8d1c1ec22f9cd56f4/openwrt).

## SHA-256

```text
df241d0d61b69940dfcd2da144ed8f28a3c942634466c9b1104d824eb4815f04  luci-app-kakushi_0.2.1-r1_x86_64.ipk
65cd6788a3c403e26cedf1c5c290b682b17b6302b40d50e4bd62539f07f56bd4  luci-app-kakushi-0.2.1-r1.apk
a86aba863bacd644a709784d47988650ce7541285ffd63c5ed4fddb088b95ab7  luci-app-kakushi_0.2.1-r1_arm_cortex-a15_neon-vfpv4.ipk
20fd1898ea978455d0f50101082050e9492065aa8149f80df7379816fe8c7042  luci-app-kakushi-0.2.1-r1_arm_cortex-a15_neon-vfpv4.apk
d9abb51d52821a3422c694c47de150956fee9baec0ffbc2237b5371493eb177e  luci-app-kakushi_0.2.1-r1_aarch64_generic.ipk
8ce3bc77cb7ad62d8c3e386531686042d8ee4ef751847ee423407c3741846671  luci-app-kakushi-0.2.1-r1_aarch64_generic.apk
```
