package com.phoneuse.i18n

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ArabicTest {
    @Test fun followsArabicLocalesAndKeepsUnknownStrings() {
        assertTrue(Lang.isArabic(Locale.forLanguageTag("ar-EG")))
        assertFalse(Lang.isArabic(Locale.KOREA))
        assertEquals("الإعدادات", ArabicStrings.translate("Settings"))
        assertEquals("ثانيتان", ArabicStrings.translate("2 seconds"))
        assertEquals("999999999999 seconds", ArabicStrings.translate("999999999999 seconds"))
        assertEquals("OpenPhoneUse", ArabicStrings.translate("OpenPhoneUse"))
    }
}
