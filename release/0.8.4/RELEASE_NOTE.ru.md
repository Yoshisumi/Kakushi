# Kakushi for Android 0.8.4

[简体中文](RELEASE_NOTE.md) · **Русский** · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2026-12-26** · Код версии `30`

## Повторное подключение сопряжённых устройств

- При потере или смене сети удалённое управление остаётся включённым. После восстановления сети служба снова открывает тот же порт. Повторное сопряжение не требуется. Если локальный IP изменился, обновите адрес на управляющем устройстве.
- Автоматически обновляется только состояние. Команды не повторяются. Отключение, отзыв доступа и срок действия приглашений в пять минут сохранены.
- В настройках приложений отображается **Kakushi for Android**, на главном экране телефона и телевизора — **Kakushi**.

## Установка и обновление

| Файл | Для каких устройств подходит | Размер |
|---|---|---:|
| [`Kakushi-0.8.4-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4-arm.apk) | Телефоны, планшеты и телевизоры с процессорами ARM (32/64 бита) | 112.93 MiB |
| [`Kakushi-0.8.4-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4-x86.apk) | Устройства на базе x86 и образы эмуляторов x86 и x86_64 | 140.75 MiB |
| [`Kakushi-0.8.4.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4.apk) | Универсальная версия со всеми четырьмя ABI | 250.80 MiB |

## Исходный код

Скачайте [исходный код этой версии](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.4.zip), распакуйте архив и выполните `python3 tools/sources.py --fetch` в корне проекта, чтобы получить нужные версии FlClash и Concord. См. [руководство по сборке](https://github.com/Yoshisumi/Kakushi/blob/v0.8.4/README.ru.md#build-from-source).

## SHA-256

```text
a09252abba5f8a81aa6b9c0953caa0b66d0acc42eb15c008eaadc4b776682d4b  Kakushi-0.8.4-arm.apk
e4271b65f6ee1b828c4e7932e2ea15c32dfa813e128205fc0df0f8315d78fd22  Kakushi-0.8.4-x86.apk
75a955c1ee446657a44b37f4074261a18183ea4c5c9e92233b6184bffd9cb370  Kakushi-0.8.4.apk
```
