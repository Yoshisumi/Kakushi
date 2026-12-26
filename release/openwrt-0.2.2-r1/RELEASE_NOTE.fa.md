# Kakushi for OpenWrt 0.2.2-r1

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · **فارسی** · [العربية](RELEASE_NOTE.ar.md)

این **نسخهٔ پیش‌انتشار** برای روترهای **x86_64 / ARMv7 / ARMv8-A** مجهز به firewall4 است.

## اتصال دوبارهٔ دستگاه‌های جفت‌شده

- هنگام قطع یا تغییر شبکه، کنترل از راه دور روشن می‌ماند. با بازگشت شبکه، سرویس دوباره همان درگاه را باز می‌کند. نیازی به جفت‌سازی دوباره نیست. اگر نشانی IP محلی تغییر کرده است، آن را در دستگاه کنترل‌کننده به‌روز کنید.
- فقط وضعیت به‌صورت خودکار به‌روز می‌شود و فرمان‌ها تکرار نمی‌شوند. خاموش کردن دستی، لغو مجوز و اعتبار پنج دقیقه‌ای دعوت‌نامه‌ها تغییری نکرده‌اند.
- عنوان صفحهٔ پیکربندی افزونه در LuCI به **Kakushi for OpenWrt** تغییر کرد.

## دانلود و ارتقا

- `x86_64` · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_x86_64.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1.apk)
- ARMv7 (`arm_cortex-a15_neon-vfpv4`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_arm_cortex-a15_neon-vfpv4.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1_arm_cortex-a15_neon-vfpv4.apk)
- ARMv8-A (`aarch64_generic`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_aarch64_generic.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1_aarch64_generic.apk)

همهٔ بسته‌ها بدون امضا هستند. ابتدا SHA-256 را بررسی کنید. هنگام ارتقا، پروکسی مدت کوتاهی قطع می‌شود. از تنظیمات نسخهٔ پشتیبان بگیرید، راه دسترسی مستقیم به مدیریت روتر را باز نگه دارید، نسخهٔ قبلی را غیرفعال کنید و مطمئن شوید که دیگر ترافیک را هدایت نمی‌کند. سپس طبق [راهنمای نصب و بازگشت به نسخهٔ قبلی](https://github.com/Yoshisumi/Kakushi/blob/openwrt-v0.2.2-r1/openwrt/README.md) پیش بروید. پس از ارتقا، در صورت نیاز کنترل از راه دور را دوباره به‌صورت دستی فعال کنید.

## آزمایش‌ها و کد منبع

**x86_64** · هر دو بسته آزمایش‌های نصب تازه و ارتقا از `0.2.1-r1` را با موفقیت پشت سر گذاشتند. [کد منبع برچسب `openwrt-v0.2.2-r1`](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/openwrt-v0.2.2-r1.tar.gz) را دانلود و از حالت فشرده خارج کنید. در شاخهٔ اصلی مخزن دستور `python3 -IB tools/sources.py --fetch` را اجرا کنید تا کد منبع نسخه‌های تعیین‌شدهٔ پروژه‌های بالادستی دریافت شود.

**ARM** · هر چهار بسته در حالت کاربری QEMU آزمایش‌های نصب و حذف آفلاین (بدون اجرای اسکریپت‌های نگهداری)، HTTP، SOCKS5 UDP و انتخاب گره را با موفقیت گذراندند. آزمایشی روی سخت‌افزار واقعی ARM انجام نشده و عملکرد TUN و هدایت ترافیک با دیوارهٔ آتش بررسی نشده است. [کد منبع ساخت بسته‌های ARM](https://github.com/Yoshisumi/Kakushi/tree/openwrt-v0.2.2-r1/openwrt).

## SHA-256

```text
4ab8d30eb4f4430699130b651233244032dbbf7a447d745a8c5a44b76d709b69  luci-app-kakushi_0.2.2-r1_x86_64.ipk
58a4af133e73d05f19711c3faa545fc6a81b916d178ccb1728151a2e7ac2bef8  luci-app-kakushi-0.2.2-r1.apk
376e8f9be64d51eb46c580ac374b6c0c4af6835fdfadc57997bed62e549efc03  luci-app-kakushi_0.2.2-r1_arm_cortex-a15_neon-vfpv4.ipk
1e30604e1dc0f50a6c4d610b682470efaa789239fe51e37531ea2d973cacc310  luci-app-kakushi-0.2.2-r1_arm_cortex-a15_neon-vfpv4.apk
974397d18bbf7ae3eb32912e1d64f822dc52384f58b8d2a264722932566a6b19  luci-app-kakushi_0.2.2-r1_aarch64_generic.ipk
fb3c0c950e695f50137d11eb1a031e4fe2c2494c2f21396bf393862ba6fe2a14  luci-app-kakushi-0.2.2-r1_aarch64_generic.apk
```
