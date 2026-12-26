# Kakushi for Android 0.8.3

[简体中文](RELEASE_NOTE.md) · **Русский** · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2026-12-24** · Код версии `29`

## Что нового

- В разделе «Настройки → Настройки прокси → Сеть → Маршрутизация» появилась опция «Направлять трафик сообщений RCS и звонков VoWiFi через прокси».
- В режимах eBPF и TProxy Kakushi теперь может перехватывать трафик RCS и VoWiFi, который раньше мог идти в обход прокси. Это помогает в тех сетях, где RCS показывает статус «Подключено», но сообщения не отправляются.

По умолчанию опция выключена. После её включения переподключитесь. К этому трафику по-прежнему применяются настройки прокси для каждого приложения и правила маршрутизации из файла конфигурации.

> [!NOTE]
> Эта опция также может повлиять на VPN-подключения по протоколу IKEv2 через встроенный VPN-клиент Android.

## Установка и обновление

| Файл | Для каких устройств подходит | Размер |
|---|---|---:|
| [`Kakushi-0.8.3-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3-arm.apk) | Телефоны, планшеты и телевизоры с процессорами ARM (32/64 бита) | 112.91 MiB |
| [`Kakushi-0.8.3-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3-x86.apk) | Устройства на базе x86 и образы эмуляторов x86 и x86_64 | 140.74 MiB |
| [`Kakushi-0.8.3.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3.apk) | Универсальная версия со всеми четырьмя ABI | 250.79 MiB |

## Исходный код

Скачайте [исходный код этой версии](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.3.zip), распакуйте архив и выполните `python3 tools/sources.py --fetch` в корне проекта, чтобы получить нужные версии FlClash и Concord. См. [руководство по сборке](https://github.com/Yoshisumi/Kakushi/blob/v0.8.3/README.ru.md#build-from-source).

## SHA-256

```text
7dab8695b19a2d76873c2ce6b6d5e9745c724b3043e84a823093adeaa04839ff  Kakushi-0.8.3-arm.apk
cfefd582d0b54e3dd55fd1617b01978019dd80a432ec726c301a92ffe27a7344  Kakushi-0.8.3-x86.apk
8d6e0753bf8eeae15003a980425ecd0ec73609c1142fabfdb920b00ca8dbf42d  Kakushi-0.8.3.apk
```
