package com.phoneuse.i18n

/** Arabic text for the model-call error messages (agent/ModelRetry.kt). Keys are the exact English strings. */
internal val arabicErrors: Map<String, String> = mapOf(
    "You've reached your model usage limit. Try again after it resets, or switch the model or sign-in in Settings." to
        "وصلت إلى حد استخدام النموذج. حاول مجدداً بعد إعادة ضبطه، أو غيّر النموذج أو طريقة تسجيل الدخول من الإعدادات.",
    "The model is busy (rate limited). Please try again in a moment." to
        "النموذج مشغول (تجاوز حد الطلبات). حاول مجدداً بعد قليل.",
    "This conversation got too long for the model. Please start a new chat." to
        "أصبحت المحادثة أطول مما يستطيع النموذج معالجته. ابدأ محادثة جديدة.",
    "Couldn't reach the model. Check your internet connection and try again." to
        "تعذّر الوصول إلى النموذج. تحقق من اتصالك بالإنترنت وحاول مجدداً.",
    "The model's answer was cut off. Please try again." to
        "انقطعت إجابة النموذج في المنتصف. حاول مجدداً.",
    "The model's answer couldn't be read. Please try again." to
        "تعذّرت قراءة إجابة النموذج. حاول مجدداً.",
)
