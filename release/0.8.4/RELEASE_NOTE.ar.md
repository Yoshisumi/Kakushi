# Kakushi for Android 0.8.4

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · **العربية**

‏**2026-12-26** · رقم الإصدار `30`

## إعادة اتصال الأجهزة المقترنة

- يبقى التحكم عن بُعد مفعّلًا عند انقطاع الشبكة أو تغيّرها. عند عودتها تعيد الخدمة فتح المنفذ نفسه من دون الحاجة إلى إعادة الإقران. إذا تغيّر عنوان IP المحلي، حدّثه على جهاز التحكّم.
- يُحدَّث الوضع تلقائيًا دون إعادة تنفيذ الأوامر. يبقى الإيقاف اليدوي وسحب الصلاحيات ومدة صلاحية الدعوة البالغة خمس دقائق كما كانت.
- يظهر اسم **Kakushi for Android** في إدارة التطبيقات ويظل **Kakushi** على الشاشة الرئيسية للهاتف والتلفزيون.

## التثبيت والترقية

| الملف | الأجهزة المناسبة | الحجم |
|---|---|---:|
| [`Kakushi-0.8.4-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4-arm.apk) | الهواتف والأجهزة اللوحية وأجهزة التلفزيون بمعمارية ARM ‏(32/64 بت) | 112.93 MiB |
| [`Kakushi-0.8.4-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4-x86.apk) | أجهزة x86 وصور المحاكيات بمعماريتَي x86 وx86_64 | 140.75 MiB |
| [`Kakushi-0.8.4.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4.apk) | الحزمة الشاملة التي تضم واجهات ABI الأربع المذكورة أعلاه | 250.80 MiB |

## الشفرة المصدرية

نزّل [الشفرة المصدرية لهذا الإصدار](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.4.zip) وفكّ ضغطها، ثم شغّل `python3 tools/sources.py --fetch` في المجلد الرئيسي للمشروع لجلب الإصدارين المحددين من FlClash وConcord. راجع [دليل البناء](https://github.com/Yoshisumi/Kakushi/blob/v0.8.4/README.ar.md#build-from-source).

## SHA-256

```text
a09252abba5f8a81aa6b9c0953caa0b66d0acc42eb15c008eaadc4b776682d4b  Kakushi-0.8.4-arm.apk
e4271b65f6ee1b828c4e7932e2ea15c32dfa813e128205fc0df0f8315d78fd22  Kakushi-0.8.4-x86.apk
75a955c1ee446657a44b37f4074261a18183ea4c5c9e92233b6184bffd9cb370  Kakushi-0.8.4.apk
```
