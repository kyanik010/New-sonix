# BACKUP NOTES — SONIX ANDROID

## Purpose
نسخة احتياطية تحفظ إصلاحات مشغل SONIX وSONIX Audio Addons.

## Source
- الفرع المصدر: `fix/sonix-update-system-single-commit`
- Commit المحفوظ: `e48e8c8dca48a998f265c5aeea38259ebe67be80`
- تاريخ النسخة: 2026-12-12

## Completed Work
- تطوير معلومات القناة وواجهة المشغل ودليل القنوات المصغر.
- تحسين اختيار المسارات الصوتية والترجمة الافتراضية واليدوية.
- تطبيق سياسة Audio Addons للسماح بـ CLEAN وNO_FREEZE فقط.
- حماية استقبال المصادر وCache وBackground Probe وRetry وتجديد الروابط وطبقة Media3.
- الحفاظ على نظام الصوت الخارجي ومصادر M3U والمزامنة.

## Preservation Rules
- الحفاظ على الإصلاحات والوظائف المذكورة.
- منع V2 وPLAY3 والمصادر غير المسموحة من Audio Addons.
- عدم التأثير على الصوت الأصلي أو M3U أو تشغيل الفيديو.
- اعتماد هذه النسخة مرجعاً للرجوع عند الحاجة.

## Verification
حالة الاختبارات والبناء تُراجع من نتائج GitHub Actions أو Gradle؛ لا يسجل هذا الملف نجاحاً غير متحقق منه.
