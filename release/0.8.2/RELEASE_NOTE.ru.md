# Kakushi 0.8.2

[简体中文](RELEASE_NOTE.md) · **Русский** · [فارسی](RELEASE_NOTE.fa.md) · [العربية](RELEASE_NOTE.ar.md)

**2026-12-24** · Код версии `28`

Исправлена ошибка, из-за которой функция «Обвести и найти» (Circle to Search with Google) после периода бездействия иногда сообщала об отсутствии подключения к сети.

Время ожидания неактивных UDP-сеансов на уровне прокси увеличено с 60 до 300 секунд, как и в настройках TUN по умолчанию. Установите обновление поверх предыдущей версии. Менять настройки не нужно.

## Установка и обновление

Если вы не знаете архитектуру устройства, выберите универсальную версию `Kakushi-0.8.2.apk`.

| Файл | Для каких устройств подходит | Размер |
|---|---|---:|
| [`Kakushi-0.8.2-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-0.8.2-arm.apk) | Большинство телефонов, планшетов, телевизоров и ТВ-приставок (ARM 32/64 бита) | 112.91 MiB |
| [`Kakushi-0.8.2-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-0.8.2-x86.apk) | Устройства на базе x86 и образы эмуляторов x86 и x86_64 | 140.74 MiB |
| [`Kakushi-0.8.2.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-0.8.2.apk) | Универсальная версия со всеми четырьмя ABI | 250.79 MiB |
| [`Kakushi-source-0.8.2.tar.gz`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-source-0.8.2.tar.gz) | Исходный код выпуска. По умолчанию собирается универсальная версия. Создание пакетов для двух ABI описано в [руководстве по сборке](https://github.com/Yoshisumi/Kakushi/blob/v0.8.2/README.ru.md#build-from-source) | 12.11 MiB |

## SHA-256

```text
6697fc89ad5be9ba57e14ce02a79aa1482fd2c6e7f336552acdf79a55e2a3db2  Kakushi-0.8.2-arm.apk
1face0be1bdd50648af97f6c5cc3c5d75c81a8c58cf69636bdeb0e7ba04849a3  Kakushi-0.8.2-x86.apk
3c04f9abd205d61618dc2927acd398b8275847d1d59382a846040423b1ff8013  Kakushi-0.8.2.apk
1e4d0146923c87f6f6c2fdcf3b75c4723c6f228a71f038cb74b2b6e17d2739e1  Kakushi-source-0.8.2.tar.gz
```
