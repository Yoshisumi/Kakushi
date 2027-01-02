# Kakushi for Android 0.9.0-alpha-r1

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · **العربية**

‏**2027-01-01** · رقم الإصدار `34` · **إصدار تجريبي**

## اختيار المحرك

على الهاتف أو الجهاز اللوحي أو التلفزيون، افصل الاتصال ثم افتح إعدادات المحرك. المحرك الافتراضي هو Concord. تُحفظ اختيارات العقد لكل محرك على حدة دون تعديل ملف YAML الأصلي.

- يدعم Kakusu وحده بروتوكول NaïveProxy. يتضمن هذا الإصدار Kakusu `0.1.0-alpha-r1` مع طبقة شبكة مكتوبة بلغة Rust ودعم روابط `naive+https` و`naive+quic`.
- يوجّه الخيار `udp-proxy` حركة UDP عبر عقدة أو مجموعة أخرى، بينما تبقى حركة TCP على العقدة الأصلية. عند ضبط `udp: true` يُتجاهل `udp-proxy` تمامًا. يستبعد Concord عقد NaïveProxy ويحظر العقد الثابتة الأخرى التي تعتمد على تحويل UDP.
- أُصلح خلل كان يسمح بإرسال طلبات `system://` المعلّقة ومحاولات إعادة إرسالها إلى خادم DNS للشبكة الجديدة عند تبديل الشبكات.

## التحكم في OpenWrt والواجهة

في إعدادات جهاز التوجيه المقترن الذي يعمل بالإصدار Kakushi for OpenWrt `0.3.0-alpha-r2`، يمكنك عرض طريقة اعتراض حركة البيانات وإيقاف الاعتراض مؤقتًا واستئنافه، واختيار المحرك بعد إيقاف الوكيل. تظهر الخيارات المتوافقة فقط مع الإصدارات الأقدم. استخدم LuCI لتعديل إعدادات الشبكة.

يغطي تأثير الضغط الآن الصف بأكمله ويتبع استدارة زوايا كل زر في المجموعة، في الواجهة العادية وواجهة Nothing.

## التثبيت والترقية

| الملف | الأجهزة المناسبة | الحجم |
|---|---|---:|
| [`Kakushi-0.9.0-alpha-r1-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1-arm.apk) | الهواتف والأجهزة اللوحية وأجهزة التلفزيون بمعمارية ARM ‏(32/64 بت) | 185.78 MiB |
| [`Kakushi-0.9.0-alpha-r1-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1-x86.apk) | الأجهزة والمحاكيات بمعماريتَي x86 وx86_64 | 240.42 MiB |
| [`Kakushi-0.9.0-alpha-r1.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.9.0-alpha-r1/Kakushi-0.9.0-alpha-r1.apk) | الحزمة الشاملة التي تضم واجهات ABI الأربع المذكورة أعلاه | 423.20 MiB |

## الشفرة المصدرية

يتضمّن المصدر عند هذا الوسم أرشيف الشفرة المصدرية للإصدار المحدد من Kakusu.

نزّل [الشفرة المصدرية للوسم `v0.9.0-alpha-r1`](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.9.0-alpha-r1.zip) وفكّ ضغطها، ثم شغّل `python3 tools/sources.py --fetch` في المجلد الرئيسي للمشروع لجلب الإصدارين المحددين من FlClash وConcord. راجع [دليل البناء](https://github.com/Yoshisumi/Kakushi/blob/v0.9.0-alpha-r1/README.ar.md#build-from-source).

تُحفظ حزمة الشفرة المصدرية المخصّصة للعمل دون اتصال بالإنترنت محليًا فقط ولا تُرفع إلى GitHub Releases.

## SHA-256

```text
8ee60dfdaadafcf9599b4c85f8cde067324b7f7248d851fef1a90841e6512c13  Kakushi-0.9.0-alpha-r1-arm.apk
e92ca5789a79b788d0793b8266e50aadaced4efb1534a26a9a29d6463af4ad75  Kakushi-0.9.0-alpha-r1-x86.apk
b8bbed2d47c2b9658ab92d7fed4b4b6088106f63bf18130f22f2ccca494a0908  Kakushi-0.9.0-alpha-r1.apk
```
