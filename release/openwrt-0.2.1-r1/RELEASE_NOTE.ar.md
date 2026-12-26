# Kakushi for OpenWrt 0.2.1-r1

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · **العربية**

**إصدار تمهيدي** لأجهزة التوجيه بمعمارية **x86_64 / ARMv7 / ARMv8-A** التي تستخدم firewall4.

## اختيار العُقد في مجموعات URL Test

- أُضيف خيار «السماح باختيار عُقد URL Test يدويًا» في LuCI ضمن «الخدمات ← Kakushi ← إعدادات الإضافة». الخيار **معطّل افتراضيًا**. عند تفعيله يمكنك تثبيت عقدة أو إلغاء تثبيتها في Zashboard، وتستمر فحوص سلامة العُقد تلقائيًا.
- بعد تغيير الخيار، اضغط على «حفظ وتطبيق» لإعادة تشغيل Kakushi تلقائيًا. عند تعطيل الخيار، تُمحى اختيارات العُقد المثبّتة في مجموعات URL Test لملف الإعداد الحالي ويعود الاختيار التلقائي. تظل اختيارات المجموعات اليدوية (Selector) محفوظة. لا تؤدي إعادة تفعيل الخيار إلى استعادة التثبيتات السابقة.

## التنزيل والترقية

- `x86_64` · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_x86_64.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1.apk)
- ARMv7 (`arm_cortex-a15_neon-vfpv4`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_arm_cortex-a15_neon-vfpv4.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1_arm_cortex-a15_neon-vfpv4.apk)
- ARMv8-A (`aarch64_generic`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi_0.2.1-r1_aarch64_generic.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.1-r1/luci-app-kakushi-0.2.1-r1_aarch64_generic.apk)

جميع الحزم غير موقّعة. تحقّق من قيمة SHA-256 أولًا. تنقطع خدمة الوكيل لفترة وجيزة أثناء الترقية. احتفظ بنسخة احتياطية من الإعدادات وبوسيلة اتصال مباشر لإدارة جهاز التوجيه، ثم عطّل الإصدار السابق وتأكّد من توقّف اعتراض حركة الشبكة. اتبع [تعليمات التثبيت والرجوع إلى الإصدار السابق](https://github.com/Yoshisumi/Kakushi/blob/82b35d06118bf3819895d6d8d1c1ec22f9cd56f4/openwrt/README.md). بعد الترقية، أعد تفعيل التحكّم عن بُعد يدويًا عند الحاجة.

## الاختبارات والشيفرة المصدرية

**x86_64** · اجتازت كلتا الحزمتين اختبارات التثبيت من الصفر والترقية من `0.2.0-r1`. نزّل [الشيفرة المصدرية للوسم `openwrt-v0.2.1-r1`](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/openwrt-v0.2.1-r1.tar.gz) وفكّ ضغطها. نفّذ `python3 -IB tools/sources.py --fetch` من المجلد الجذر للمستودع لجلب الشيفرة المصدرية للإصدارات المحدّدة من المشاريع الأصلية.

**ARM** · اجتازت الحزم الأربع في وضع المستخدم في QEMU اختبارات التثبيت والإزالة دون اتصال (مع تخطّي سكربتات الصيانة)، وHTTP وSOCKS5 UDP واختيار العُقد. لم تُجرَ اختبارات على أجهزة ARM فعلية، ولم يُختبر عمل TUN أو اعتراض حركة الشبكة عبر جدار الحماية. [الشيفرة المصدرية لبناء حزم ARM](https://github.com/Yoshisumi/Kakushi/tree/82b35d06118bf3819895d6d8d1c1ec22f9cd56f4/openwrt).

## SHA-256

```text
df241d0d61b69940dfcd2da144ed8f28a3c942634466c9b1104d824eb4815f04  luci-app-kakushi_0.2.1-r1_x86_64.ipk
65cd6788a3c403e26cedf1c5c290b682b17b6302b40d50e4bd62539f07f56bd4  luci-app-kakushi-0.2.1-r1.apk
a86aba863bacd644a709784d47988650ce7541285ffd63c5ed4fddb088b95ab7  luci-app-kakushi_0.2.1-r1_arm_cortex-a15_neon-vfpv4.ipk
20fd1898ea978455d0f50101082050e9492065aa8149f80df7379816fe8c7042  luci-app-kakushi-0.2.1-r1_arm_cortex-a15_neon-vfpv4.apk
d9abb51d52821a3422c694c47de150956fee9baec0ffbc2237b5371493eb177e  luci-app-kakushi_0.2.1-r1_aarch64_generic.ipk
8ce3bc77cb7ad62d8c3e386531686042d8ee4ef751847ee423407c3741846671  luci-app-kakushi-0.2.1-r1_aarch64_generic.apk
```
