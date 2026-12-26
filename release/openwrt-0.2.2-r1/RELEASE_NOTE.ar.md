# Kakushi for OpenWrt 0.2.2-r1

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · **العربية**

**إصدار تمهيدي** لأجهزة التوجيه بمعمارية **x86_64 / ARMv7 / ARMv8-A** التي تستخدم firewall4.

## إعادة اتصال الأجهزة المقترنة

- يبقى التحكم عن بُعد مفعّلًا عند انقطاع الشبكة أو تغيّرها. عند عودتها تعيد الخدمة فتح المنفذ نفسه من دون الحاجة إلى إعادة الإقران. إذا تغيّر عنوان IP المحلي، حدّثه على جهاز التحكّم.
- يُحدَّث الوضع تلقائيًا دون إعادة تنفيذ الأوامر. يبقى الإيقاف اليدوي وسحب الصلاحيات ومدة صلاحية الدعوة البالغة خمس دقائق كما كانت.
- تغيّر عنوان صفحة إعدادات الإضافة في LuCI إلى **Kakushi for OpenWrt**.

## التنزيل والترقية

- `x86_64` · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_x86_64.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1.apk)
- ARMv7 (`arm_cortex-a15_neon-vfpv4`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_arm_cortex-a15_neon-vfpv4.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1_arm_cortex-a15_neon-vfpv4.apk)
- ARMv8-A (`aarch64_generic`) · [IPK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi_0.2.2-r1_aarch64_generic.ipk) · [APK](https://github.com/Yoshisumi/Kakushi/releases/download/openwrt-v0.2.2-r1/luci-app-kakushi-0.2.2-r1_aarch64_generic.apk)

جميع الحزم غير موقّعة. تحقّق من قيمة SHA-256 أولًا. تنقطع خدمة الوكيل لفترة وجيزة أثناء الترقية. احتفظ بنسخة احتياطية من الإعدادات وبوسيلة اتصال مباشر لإدارة جهاز التوجيه، ثم عطّل الإصدار السابق وتأكّد من توقّف اعتراض حركة الشبكة. اتبع [تعليمات التثبيت والرجوع إلى الإصدار السابق](https://github.com/Yoshisumi/Kakushi/blob/openwrt-v0.2.2-r1/openwrt/README.md). بعد الترقية، أعد تفعيل التحكّم عن بُعد يدويًا عند الحاجة.

## الاختبارات والشيفرة المصدرية

**x86_64** · اجتازت كلتا الحزمتين اختبارات التثبيت من الصفر والترقية من `0.2.1-r1`. نزّل [الشيفرة المصدرية للوسم `openwrt-v0.2.2-r1`](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/openwrt-v0.2.2-r1.tar.gz) وفكّ ضغطها. نفّذ `python3 -IB tools/sources.py --fetch` من المجلد الجذر للمستودع لجلب الشيفرة المصدرية للإصدارات المحدّدة من المشاريع الأصلية.

**ARM** · اجتازت الحزم الأربع في وضع المستخدم في QEMU اختبارات التثبيت والإزالة دون اتصال (مع تخطّي سكربتات الصيانة)، وHTTP وSOCKS5 UDP واختيار العُقد. لم تُجرَ اختبارات على أجهزة ARM فعلية، ولم يُختبر عمل TUN أو اعتراض حركة الشبكة عبر جدار الحماية. [الشيفرة المصدرية لبناء حزم ARM](https://github.com/Yoshisumi/Kakushi/tree/openwrt-v0.2.2-r1/openwrt).

## SHA-256

```text
4ab8d30eb4f4430699130b651233244032dbbf7a447d745a8c5a44b76d709b69  luci-app-kakushi_0.2.2-r1_x86_64.ipk
58a4af133e73d05f19711c3faa545fc6a81b916d178ccb1728151a2e7ac2bef8  luci-app-kakushi-0.2.2-r1.apk
376e8f9be64d51eb46c580ac374b6c0c4af6835fdfadc57997bed62e549efc03  luci-app-kakushi_0.2.2-r1_arm_cortex-a15_neon-vfpv4.ipk
1e30604e1dc0f50a6c4d610b682470efaa789239fe51e37531ea2d973cacc310  luci-app-kakushi-0.2.2-r1_arm_cortex-a15_neon-vfpv4.apk
974397d18bbf7ae3eb32912e1d64f822dc52384f58b8d2a264722932566a6b19  luci-app-kakushi_0.2.2-r1_aarch64_generic.ipk
fb3c0c950e695f50137d11eb1a031e4fe2c2494c2f21396bf393862ba6fe2a14  luci-app-kakushi-0.2.2-r1_aarch64_generic.apk
```
