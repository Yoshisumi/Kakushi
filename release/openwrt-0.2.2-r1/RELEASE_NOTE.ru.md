# Kakushi for OpenWrt 0.2.2-r1

[简体中文](RELEASE_NOTE.md) · **Русский** · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**Предварительный выпуск** для маршрутизаторов **x86_64 / ARMv7 / ARMv8-A** с firewall4.

## Повторное подключение сопряжённых устройств

- При потере или смене сети удалённое управление остаётся включённым. После восстановления сети служба снова открывает тот же порт. Повторное сопряжение не требуется. Если локальный IP изменился, обновите адрес на управляющем устройстве.
- Автоматически обновляется только состояние. Команды не повторяются. Отключение, отзыв доступа и срок действия приглашений в пять минут сохранены.
- Заголовок страницы конфигурации в LuCI — **Kakushi for OpenWrt**.

## Загрузка и обновление

- `x86_64` · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_x86_64.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1.apk)
- ARMv7 (`arm_cortex-a15_neon-vfpv4`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_arm_cortex-a15_neon-vfpv4.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1_arm_cortex-a15_neon-vfpv4.apk)
- ARMv8-A (`aarch64_generic`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_aarch64_generic.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1_aarch64_generic.apk)

Все пакеты без подписи. Сверьте SHA-256. При обновлении работа прокси ненадолго прервётся. Сохраните резервную копию настроек, обеспечьте прямой доступ к маршрутизатору, отключите старую версию и убедитесь, что перехват трафика прекращён. Следуйте [инструкции по установке и откату](https://github.com/Yoshisumi/Kakushi/blob/openwrt-v0.2.2-r1/openwrt/README.md). После обновления при необходимости снова включите удалённое управление вручную.

## Проверки и исходный код

**x86_64** · Для обоих пакетов проверены чистая установка и обновление с `0.2.1-r1`. Скачайте и распакуйте [исходный код по тегу `openwrt-v0.2.2-r1`](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/openwrt-v0.2.2-r1.tar.gz). В корне проекта выполните `python3 -IB tools/sources.py --fetch`, чтобы получить исходный код зависимостей зафиксированных версий.

**ARM** · В пользовательском режиме QEMU все четыре пакета прошли проверку автономной установки и удаления (без запуска скриптов обслуживания), HTTP, SOCKS5 UDP и выбора узла. На физических устройствах ARM тесты не проводились. Работа TUN и перехват трафика через межсетевой экран не проверялись. [Исходный код сборок ARM](https://github.com/Yoshisumi/Kakushi/tree/openwrt-v0.2.2-r1/openwrt).

## SHA-256

```text
4ab8d30eb4f4430699130b651233244032dbbf7a447d745a8c5a44b76d709b69  luci-app-kakushi_0.2.2-r1_x86_64.ipk
58a4af133e73d05f19711c3faa545fc6a81b916d178ccb1728151a2e7ac2bef8  luci-app-kakushi-0.2.2-r1.apk
376e8f9be64d51eb46c580ac374b6c0c4af6835fdfadc57997bed62e549efc03  luci-app-kakushi_0.2.2-r1_arm_cortex-a15_neon-vfpv4.ipk
1e30604e1dc0f50a6c4d610b682470efaa789239fe51e37531ea2d973cacc310  luci-app-kakushi-0.2.2-r1_arm_cortex-a15_neon-vfpv4.apk
974397d18bbf7ae3eb32912e1d64f822dc52384f58b8d2a264722932566a6b19  luci-app-kakushi_0.2.2-r1_aarch64_generic.ipk
fb3c0c950e695f50137d11eb1a031e4fe2c2494c2f21396bf393862ba6fe2a14  luci-app-kakushi-0.2.2-r1_aarch64_generic.apk
```
