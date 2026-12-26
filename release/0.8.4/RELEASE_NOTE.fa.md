# Kakushi for Android 0.8.4

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · **فارسی** · [العربية](RELEASE_NOTE.ar.md)

**2026-12-26** · کد نسخه `30`

## اتصال دوبارهٔ دستگاه‌های جفت‌شده

- هنگام قطع یا تغییر شبکه، کنترل از راه دور روشن می‌ماند. با بازگشت شبکه، سرویس دوباره همان درگاه را باز می‌کند. نیازی به جفت‌سازی دوباره نیست. اگر نشانی IP محلی تغییر کرده است، آن را در دستگاه کنترل‌کننده به‌روز کنید.
- فقط وضعیت به‌صورت خودکار به‌روز می‌شود و فرمان‌ها تکرار نمی‌شوند. خاموش کردن دستی، لغو مجوز و اعتبار پنج دقیقه‌ای دعوت‌نامه‌ها تغییری نکرده‌اند.
- نام برنامه در مدیریت برنامه‌ها **Kakushi for Android** و روی صفحهٔ اصلی گوشی و تلویزیون همچنان **Kakushi** است.

## نصب و ارتقا

| فایل | دستگاه‌های سازگار | حجم |
|---|---|---:|
| [`Kakushi-0.8.4-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4-arm.apk) | گوشی‌ها، تبلت‌ها و تلویزیون‌های مجهز به ARM ‏۳۲ یا ۶۴ بیتی | 112.93 MiB |
| [`Kakushi-0.8.4-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4-x86.apk) | دستگاه‌های x86 و ایمیج‌های شبیه‌ساز x86 و x86_64 | 140.75 MiB |
| [`Kakushi-0.8.4.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.4/Kakushi-0.8.4.apk) | نسخهٔ جامع، شامل هر 4 رابط ABI بالا | 250.80 MiB |

## کد منبع

[کد منبع این نسخه](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.4.zip) را دانلود و از حالت فشرده خارج کنید. برای دریافت نسخه‌های مشخص‌شدهٔ FlClash و Concord، دستور `python3 tools/sources.py --fetch` را در ریشهٔ پروژه اجرا کنید. [راهنمای ساخت](https://github.com/Yoshisumi/Kakushi/blob/v0.8.4/README.fa.md#build-from-source)

## SHA-256

```text
a09252abba5f8a81aa6b9c0953caa0b66d0acc42eb15c008eaadc4b776682d4b  Kakushi-0.8.4-arm.apk
e4271b65f6ee1b828c4e7932e2ea15c32dfa813e128205fc0df0f8315d78fd22  Kakushi-0.8.4-x86.apk
75a955c1ee446657a44b37f4074261a18183ea4c5c9e92233b6184bffd9cb370  Kakushi-0.8.4.apk
```
