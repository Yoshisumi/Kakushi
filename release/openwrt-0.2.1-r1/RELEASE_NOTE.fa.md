# Kakushi for OpenWrt 0.2.1-r1

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · **فارسی** · [العربية](RELEASE_NOTE.ar.md)

این **نسخهٔ پیش‌انتشار** برای روترهای **x86_64 / ARMv7 / ARMv8-A** مجهز به firewall4 است.

## انتخاب گره در گروه‌های URL Test

- در LuCI، در مسیر «سرویس‌ها ← Kakushi ← تنظیمات افزونه»، گزینهٔ «اجازهٔ انتخاب دستی گره در گروه‌های URL Test» اضافه شده و **به‌طور پیش‌فرض خاموش است**. با روشن کردن آن می‌توانید در Zashboard گرهی را ثابت کنید یا آن را از حالت ثابت خارج کنید. بررسی خودکار سلامت گره‌ها ادامه می‌یابد.
- پس از تغییر گزینه، روی «ذخیره و اعمال» بزنید تا Kakushi به‌طور خودکار راه‌اندازی مجدد شود. با خاموش کردن گزینه، انتخاب‌های ثابت گروه‌های URL Test در پیکربندی فعلی پاک می‌شوند و انتخاب خودکار از سر گرفته می‌شود. انتخاب‌های گروه‌های دستی (Selector) حفظ می‌شوند. با روشن کردن دوبارهٔ گزینه، انتخاب‌های ثابت قبلی برنمی‌گردند.

## دانلود و ارتقا

- `x86_64` · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_x86_64.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1.apk)
- ARMv7 (`arm_cortex-a15_neon-vfpv4`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_arm_cortex-a15_neon-vfpv4.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1_arm_cortex-a15_neon-vfpv4.apk)
- ARMv8-A (`aarch64_generic`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_aarch64_generic.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1_aarch64_generic.apk)

همهٔ بسته‌ها بدون امضا هستند. ابتدا SHA-256 را بررسی کنید. هنگام ارتقا، پروکسی مدت کوتاهی قطع می‌شود. از تنظیمات نسخهٔ پشتیبان بگیرید، راه دسترسی مستقیم به مدیریت روتر را باز نگه دارید، نسخهٔ قبلی را غیرفعال کنید و مطمئن شوید که دیگر ترافیک را هدایت نمی‌کند. سپس طبق [راهنمای نصب و بازگشت به نسخهٔ قبلی](https://github.com/Yoshisumi/Kakushi/blob/82b35d06118bf3819895d6d8d1c1ec22f9cd56f4/openwrt/README.md) پیش بروید. پس از ارتقا، در صورت نیاز کنترل از راه دور را دوباره به‌صورت دستی فعال کنید.

## آزمایش‌ها و کد منبع

**x86_64** · هر دو بسته آزمایش‌های نصب تازه و ارتقا از `0.2.0-r1` را با موفقیت پشت سر گذاشتند. [کد منبع برچسب `openwrt-v0.2.1-r1`](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/openwrt-v0.2.1-r1.tar.gz) را دانلود و از حالت فشرده خارج کنید. در شاخهٔ اصلی مخزن دستور `python3 -IB tools/sources.py --fetch` را اجرا کنید تا کد منبع نسخه‌های تعیین‌شدهٔ پروژه‌های بالادستی دریافت شود.

**ARM** · هر چهار بسته در حالت کاربری QEMU آزمایش‌های نصب و حذف آفلاین (بدون اجرای اسکریپت‌های نگهداری)، HTTP، SOCKS5 UDP و انتخاب گره را با موفقیت گذراندند. آزمایشی روی سخت‌افزار واقعی ARM انجام نشده و عملکرد TUN و هدایت ترافیک با دیوارهٔ آتش بررسی نشده است. [کد منبع ساخت بسته‌های ARM](https://github.com/Yoshisumi/Kakushi/tree/82b35d06118bf3819895d6d8d1c1ec22f9cd56f4/openwrt).

## SHA-256

```text
df241d0d61b69940dfcd2da144ed8f28a3c942634466c9b1104d824eb4815f04  luci-app-kakushi_0.2.1-r1_x86_64.ipk
65cd6788a3c403e26cedf1c5c290b682b17b6302b40d50e4bd62539f07f56bd4  luci-app-kakushi-0.2.1-r1.apk
a86aba863bacd644a709784d47988650ce7541285ffd63c5ed4fddb088b95ab7  luci-app-kakushi_0.2.1-r1_arm_cortex-a15_neon-vfpv4.ipk
20fd1898ea978455d0f50101082050e9492065aa8149f80df7379816fe8c7042  luci-app-kakushi-0.2.1-r1_arm_cortex-a15_neon-vfpv4.apk
d9abb51d52821a3422c694c47de150956fee9baec0ffbc2237b5371493eb177e  luci-app-kakushi_0.2.1-r1_aarch64_generic.ipk
8ce3bc77cb7ad62d8c3e386531686042d8ee4ef751847ee423407c3741846671  luci-app-kakushi-0.2.1-r1_aarch64_generic.apk
```
