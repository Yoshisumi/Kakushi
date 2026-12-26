# Kakushi for Android 0.8.3

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · **العربية**

‏**2026-12-24** · رقم الإصدار `29`

## الميزات الجديدة

- أُضيف خيار «تمرير بيانات رسائل RCS ومكالمات VoWiFi عبر الوكيل» ضمن «الإعدادات ← إعدادات الوكيل ← الشبكة ← التوجيه».
- أصبح بإمكان Kakushi في وضعَي eBPF وTProxy توجيه حركة بيانات RCS وVoWiFi التي كان من الممكن أن تتجاوز الوكيل. يساعد ذلك في حلّ مشكلة تعذّر إرسال الرسائل على بعض الشبكات رغم ظهور حالة RCS على أنها «متصل».

هذا الخيار معطّل افتراضيًا. أعد الاتصال بعد تفعيله. تظلّ حركة البيانات هذه خاضعة لإعدادات الوكيل الخاصة بكل تطبيق ولقواعد التوجيه الواردة في ملف الإعداد.

> [!NOTE]
> قد يؤثر هذا الخيار أيضًا في اتصالات VPN التي تستخدم ميزة IKEv2 المدمجة في نظام Android.

## التثبيت والترقية

| الملف | الأجهزة المناسبة | الحجم |
|---|---|---:|
| [`Kakushi-0.8.3-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3-arm.apk) | الهواتف والأجهزة اللوحية وأجهزة التلفزيون بمعمارية ARM ‏(32/64 بت) | 112.91 MiB |
| [`Kakushi-0.8.3-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3-x86.apk) | أجهزة x86 وصور المحاكيات بمعماريتَي x86 وx86_64 | 140.74 MiB |
| [`Kakushi-0.8.3.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.3/Kakushi-0.8.3.apk) | الحزمة الشاملة التي تضم واجهات ABI الأربع المذكورة أعلاه | 250.79 MiB |

## الشفرة المصدرية

نزّل [الشفرة المصدرية لهذا الإصدار](https://github.com/Yoshisumi/Kakushi/archive/refs/tags/v0.8.3.zip) وفكّ ضغطها، ثم شغّل `python3 tools/sources.py --fetch` في المجلد الرئيسي للمشروع لجلب الإصدارين المحددين من FlClash وConcord. راجع [دليل البناء](https://github.com/Yoshisumi/Kakushi/blob/v0.8.3/README.ar.md#build-from-source).

## SHA-256

```text
7dab8695b19a2d76873c2ce6b6d5e9745c724b3043e84a823093adeaa04839ff  Kakushi-0.8.3-arm.apk
cfefd582d0b54e3dd55fd1617b01978019dd80a432ec726c301a92ffe27a7344  Kakushi-0.8.3-x86.apk
8d6e0753bf8eeae15003a980425ecd0ec73609c1142fabfdb920b00ca8dbf42d  Kakushi-0.8.3.apk
```
