# Kakushi for Android 0.9.0-alpha-r1

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · **فارسی** · [العربية](RELEASE_NOTE.ar.md)

**2027-01-01** · کد نسخه `34` · **پیش‌انتشار**

## انتخاب هسته

در گوشی، تبلت یا تلویزیون، ابتدا اتصال را قطع کنید و سپس به تنظیمات هسته بروید. گزینهٔ پیش‌فرض Concord است. گره‌های انتخابی هر هسته جداگانه ذخیره می‌شوند و فایل YAML اصلی تغییر نمی‌کند.

- فقط Kakusu از NaïveProxy پشتیبانی می‌کند. هستهٔ Kakusu `0.1.0-alpha-r1` از پیاده‌سازی شبکه به زبان Rust استفاده می‌کند و پیوندهای `naive+https` و `naive+quic` را می‌پذیرد.
- با `udp-proxy` می‌توانید ترافیک UDP را به گره یا گروه دیگری بسپارید. ترافیک TCP از گره اصلی عبور می‌کند. با `udp: true` مقدار `udp-proxy` نادیده گرفته می‌شود. Concord گره‌های NaïveProxy را کنار می‌گذارد و سایر گره‌های ثابت با واگذاری فعال UDP را مسدود می‌کند.
- مشکل ارسال درخواست‌های در صف و تلاش‌های مجدد `system://` به سرور DNS شبکهٔ جدید هنگام تغییر شبکه برطرف شد.

## کنترل OpenWrt و رابط کاربری

در تنظیمات روتر جفت‌شده با نسخهٔ Kakushi for OpenWrt `0.3.0-alpha-r2` می‌توانید روش هدایت ترافیک را ببینید، هدایت را موقتاً متوقف و دوباره فعال کنید و پس از توقف پروکسی هسته را تغییر دهید. برای نسخه‌های قدیمی فقط گزینه‌های سازگار نمایش داده می‌شود. تنظیمات شبکه را در LuCI تغییر دهید.

در رابط عادی و حالت Nothing، جلوهٔ لمس اکنون تمام ردیف را می‌پوشاند و با گوشه‌های گرد هر دکمه در گروه هماهنگ است.

## نصب و ارتقا

| فایل | دستگاه‌های سازگار | حجم |
|---|---|---:|
| [`Kakushi-0.9.0-alpha-r1-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1-arm.apk) | گوشی‌ها، تبلت‌ها و تلویزیون‌های مجهز به ARM ‏۳۲ یا ۶۴ بیتی | 185.78 MiB |
| [`Kakushi-0.9.0-alpha-r1-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1-x86.apk) | دستگاه‌ها و شبیه‌سازهای x86 و x86_64 | 240.42 MiB |
| [`Kakushi-0.9.0-alpha-r1.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1.apk) | نسخهٔ جامع، شامل هر چهار رابط ABI بالا | 423.20 MiB |

## کد منبع

کد منبع این برچسب شامل آرشیو نسخهٔ مشخص‌شدهٔ Kakusu است.

[کد منبع برچسب `v0.9.0-alpha-r1`](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.9.0-alpha-r1.zip) را دانلود و از حالت فشرده خارج کنید. برای دریافت نسخه‌های مشخص‌شدهٔ FlClash و Concord، دستور `python3 tools/sources.py --fetch` را در ریشهٔ پروژه اجرا کنید. [راهنمای ساخت](https://github.com/Yoshisumi/Kakushi/blob/v0.9.0-alpha-r1/README.fa.md#build-from-source)

بستهٔ آفلاین کد منبع فقط به‌صورت محلی نگهداری می‌شود و در GitHub Releases بارگذاری نمی‌شود.

## SHA-256

```text
8ee60dfdaadafcf9599b4c85f8cde067324b7f7248d851fef1a90841e6512c13  Kakushi-0.9.0-alpha-r1-arm.apk
e92ca5789a79b788d0793b8266e50aadaced4efb1534a26a9a29d6463af4ad75  Kakushi-0.9.0-alpha-r1-x86.apk
b8bbed2d47c2b9658ab92d7fed4b4b6088106f63bf18130f22f2ccca494a0908  Kakushi-0.9.0-alpha-r1.apk
```
