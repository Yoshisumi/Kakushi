# Kakushi 0.8.2

[简体中文](RELEASE_NOTE.md) · [Русский](RELEASE_NOTE.ru.md) · [فارسی](RELEASE_NOTE.fa.md) · **العربية**

‏**2026-12-24** · رقم الإصدار `28`

أُصلحت مشكلة كانت تؤدي أحيانًا إلى ظهور رسالة تفيد بتعذّر الاتصال بالشبكة عند استخدام ميزة «دائرة البحث» من Google ‏(Circle to Search with Google) بعد فترة من الخمول.

زادت مهلة خمول جلسات UDP في طبقة الوكيل من 60 إلى 300 ثانية لتطابق المهلة الافتراضية في TUN. يمكنك تثبيت التحديث مباشرةً فوق الإصدار السابق دون تغيير الإعدادات.

## التثبيت والترقية

إذا لم تكن متأكدًا من معمارية جهازك، فاختر الحزمة الشاملة `Kakushi-0.8.2.apk`.

| الملف | الأجهزة المناسبة | الحجم |
|---|---|---:|
| [`Kakushi-0.8.2-arm.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-0.8.2-arm.apk) | معظم الهواتف والأجهزة اللوحية وأجهزة التلفزيون وصناديق التلفزيون (ARM بعرض 32/64 بت) | 112.91 MiB |
| [`Kakushi-0.8.2-x86.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-0.8.2-x86.apk) | أجهزة x86 وصور المحاكيات بمعماريتَي x86 وx86_64 | 140.74 MiB |
| [`Kakushi-0.8.2.apk`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-0.8.2.apk) | الحزمة الشاملة التي تضم واجهات ABI الأربع المذكورة أعلاه | 250.79 MiB |
| [`Kakushi-source-0.8.2.tar.gz`](https://github.com/Yoshisumi/Kakushi/releases/download/v0.8.2/Kakushi-source-0.8.2.tar.gz) | الشفرة المصدرية المطابقة للإصدار. ينتج البناء افتراضيًا الحزمة الشاملة. لإنشاء حزمة تضم معماريتين، راجع [دليل البناء](https://github.com/Yoshisumi/Kakushi/blob/v0.8.2/README.ar.md#build-from-source) | 12.11 MiB |

## SHA-256

```text
6697fc89ad5be9ba57e14ce02a79aa1482fd2c6e7f336552acdf79a55e2a3db2  Kakushi-0.8.2-arm.apk
1face0be1bdd50648af97f6c5cc3c5d75c81a8c58cf69636bdeb0e7ba04849a3  Kakushi-0.8.2-x86.apk
3c04f9abd205d61618dc2927acd398b8275847d1d59382a846040423b1ff8013  Kakushi-0.8.2.apk
1e4d0146923c87f6f6c2fdcf3b75c4723c6f228a71f038cb74b2b6e17d2739e1  Kakushi-source-0.8.2.tar.gz
```
