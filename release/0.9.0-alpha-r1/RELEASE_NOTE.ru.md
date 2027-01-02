# Kakushi for Android 0.9.0-alpha-r1

[简体中文](RELEASE_NOTE.md) · **Русский** · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2027-01-01** · Код версии `34` · **Предварительный выпуск**

## Выбор ядра

На телефоне, планшете или телевизоре отключите прокси и откройте настройки ядра. По умолчанию используется Concord. Оба ядра сохраняют выбранные узлы отдельно, исходный YAML не меняется.

- Только Kakusu поддерживает NaïveProxy. В эту версию входит Kakusu `0.1.0-alpha-r1` с сетевым стеком на Rust и поддержкой ссылок `naive+https` и `naive+quic`.
- Параметр `udp-proxy` направляет UDP через другой узел или группу, а TCP остаётся на исходном узле. При `udp: true` параметр `udp-proxy` игнорируется. Concord исключает NaïveProxy и блокирует другие статические узлы с активным перенаправлением UDP.
- Исправлена ошибка, при которой отложенные и повторные запросы `system://` могли попасть на DNS-сервер новой сети.

## Управление OpenWrt и интерфейс

В настройках сопряжённого маршрутизатора с Kakushi for OpenWrt `0.3.0-alpha-r2` можно просмотреть способ перехвата трафика, приостановить и возобновить перехват, а после остановки прокси выбрать ядро. Для более старых версий показаны только совместимые действия. Сетевые настройки изменяются в LuCI.

В обычном интерфейсе и в режиме Nothing эффект нажатия теперь покрывает всю строку и повторяет скругления каждой кнопки в группе.

## Установка и обновление

| Файл | Для каких устройств подходит | Размер |
|---|---|---:|
| [`Kakushi-0.9.0-alpha-r1-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1-arm.apk) | Телефоны, планшеты и телевизоры с процессорами ARM (32/64 бита) | 185.78 MiB |
| [`Kakushi-0.9.0-alpha-r1-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1-x86.apk) | Устройства и эмуляторы x86 и x86_64 | 240.42 MiB |
| [`Kakushi-0.9.0-alpha-r1.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1.apk) | Универсальная версия со всеми четырьмя ABI | 423.20 MiB |

## Исходный код

В исходный код по тегу включён архив зафиксированной версии Kakusu.

Скачайте [исходный код по тегу `v0.9.0-alpha-r1`](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.9.0-alpha-r1.zip), распакуйте архив и выполните `python3 tools/sources.py --fetch` в корне проекта, чтобы получить нужные версии FlClash и Concord. См. [руководство по сборке](https://github.com/Yoshisumi/Kakushi/blob/v0.9.0-alpha-r1/README.ru.md#build-from-source).

Архив исходного кода для автономной сборки хранится только локально и не публикуется в GitHub Releases.

## SHA-256

```text
8ee60dfdaadafcf9599b4c85f8cde067324b7f7248d851fef1a90841e6512c13  Kakushi-0.9.0-alpha-r1-arm.apk
e92ca5789a79b788d0793b8266e50aadaced4efb1534a26a9a29d6463af4ad75  Kakushi-0.9.0-alpha-r1-x86.apk
b8bbed2d47c2b9658ab92d7fed4b4b6088106f63bf18130f22f2ccca494a0908  Kakushi-0.9.0-alpha-r1.apk
```
