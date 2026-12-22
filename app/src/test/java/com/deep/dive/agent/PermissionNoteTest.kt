package com.deep.dive.agent

import com.deep.dive.i18n.Lang
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PermissionNoteTest {
    private val HANGUL = Regex("[가-힣]")
    private var saved = true

    @Before fun remember() { saved = Lang.korean }
    @After fun restore() { Lang.korean = saved }

    @Test fun koreanNamesTheKoreanSettings() {
        Lang.korean = true
        val t = PermissionNote.text("권한 필요: 위치", "위치")
        assertTrue(t, t.contains("deep-dive > 설정 > 폰 권한") && t.contains("위치"))
        assertFalse(t, t.contains("—"))
    }

    @Test fun englishNamesTheEnglishSettingsAndHasNoHangul() {
        Lang.korean = false
        val t = PermissionNote.text("Permission needed", "Location")
        assertTrue(t, t.contains("deep-dive > Settings > Phone permissions") && t.contains("Location"))
        assertFalse(t, HANGUL.containsMatchIn(t.substringAfter("Permission needed")))
        assertFalse(t, t.contains("—"))
    }
}
