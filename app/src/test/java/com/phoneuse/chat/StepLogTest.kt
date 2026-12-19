package com.phoneuse.chat

import com.phoneuse.i18n.Lang
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class StepLogTest {
    private var saved = true

    @Before
    fun remember() {
        saved = Lang.korean
    }

    @After
    fun restore() {
        Lang.korean = saved
    }

    @Test fun theModelsSentenceFollowsTheAppsOwnLinesAndIsMarkedAsTheModels() {
        val own = "OpenPhoneUse tapped the screen. OpenPhoneUse couldn't confirm the outcome."
        val step = StepLog("Tap Send", own, "The message was sent.")
        Lang.korean = false
        assertEquals("$own\nThe assistant saw: The message was sent.", step.detailText)
        Lang.korean = true
        assertEquals("$own\nAI가 본 내용: The message was sent.", step.detailText)
    }

    @Test fun aRowWithoutAModelSentenceShowsOnlyTheAppsOwnLines() {
        assertEquals("You declined the confirmation.", StepLog("Tap Send", "You declined the confirmation.").detailText)
        assertNull(StepLog("Me: go on").detailText)
        assertNull(StepLog("Me: go on", observation = "Nothing to attach it to.").detailText)
    }
}
