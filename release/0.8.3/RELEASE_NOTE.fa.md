# Kakushi for Android 0.8.3

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · **فارسی** · [العربية](RELEASE_NOTE.ar.md)

**2026-12-24** · کد نسخه `29`

## قابلیت‌های جدید

- گزینهٔ «عبور ترافیک پیام‌های RCS و تماس‌های VoWiFi از پروکسی» به بخش «تنظیمات ← تنظیمات پروکسی ← شبکه ← مسیریابی» اضافه شد.
- در حالت‌های eBPF و TProxy، اکنون Kakushi می‌تواند مسیریابی ترافیک RCS و VoWiFi را که پیش‌تر ممکن بود پروکسی را دور بزند، به عهده بگیرد. در برخی شبکه‌ها، با اینکه وضعیت RCS «متصل» بود، امکان ارسال پیام وجود نداشت. این قابلیت به رفع این مشکل کمک می‌کند.

این گزینه به‌طور پیش‌فرض خاموش است. پس از روشن کردن آن، دوباره متصل شوید. مسیریابی این ترافیک همچنان بر اساس تنظیمات پروکسی هر برنامه و قواعد مسیریابی فایل پیکربندی انجام می‌شود.

> [!NOTE]
> این گزینه ممکن است بر اتصال‌های IKEv2 VPN که از قابلیت داخلی اندروید استفاده می‌کنند نیز تأثیر بگذارد.

## نصب و ارتقا

| فایل | دستگاه‌های سازگار | حجم |
|---|---|---:|
| [`Kakushi-0.8.3-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3-arm.apk) | گوشی‌ها، تبلت‌ها و تلویزیون‌های مجهز به ARM ‏۳۲ یا ۶۴ بیتی | 112.91 MiB |
| [`Kakushi-0.8.3-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3-x86.apk) | دستگاه‌های x86 و ایمیج‌های شبیه‌ساز x86 و x86_64 | 140.74 MiB |
| [`Kakushi-0.8.3.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3.apk) | نسخهٔ جامع، شامل هر 4 رابط ABI بالا | 250.79 MiB |

## کد منبع

[کد منبع این نسخه](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.3.zip) را دانلود و از حالت فشرده خارج کنید. برای دریافت نسخه‌های مشخص‌شدهٔ FlClash و Concord، دستور `python3 tools/sources.py --fetch` را در ریشهٔ پروژه اجرا کنید. [راهنمای ساخت](https://github.com/Yoshisumi/Kakushi/blob/v0.8.3/README.fa.md#build-from-source)

## SHA-256

```text
7dab8695b19a2d76873c2ce6b6d5e9745c724b3043e84a823093adeaa04839ff  Kakushi-0.8.3-arm.apk
cfefd582d0b54e3dd55fd1617b01978019dd80a432ec726c301a92ffe27a7344  Kakushi-0.8.3-x86.apk
8d6e0753bf8eeae15003a980425ecd0ec73609c1142fabfdb920b00ca8dbf42d  Kakushi-0.8.3.apk
```
