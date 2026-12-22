package com.deep.dive.agent

import com.deep.dive.i18n.Lang
import com.deep.dive.model.InputItem
import com.deep.dive.overlay.approvalQuestion
import com.deep.dive.risk.RiskCategory
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RiskyActionsGateTest {
    private class Asked : UserGate {
        val cards = mutableListOf<RiskCategory>()
        override suspend fun confirm(category: RiskCategory, summary: String): Boolean { cards += category; return false }
        override suspend fun ask(question: String, options: List<String>) = "Anna"
        override suspend fun handToUser(reason: String) = Unit
    }

    private suspend fun asks(category: RiskCategory, summary: String, beforeSending: Boolean = true): Boolean {
        val user = Asked()
        val went = RiskyActionsGate(user) { beforeSending }.confirm(category, summary)
        assertEquals("a refusal is passed on, and without a card it goes ahead", user.cards.isEmpty(), went)
        return user.cards.isNotEmpty()
    }

    @Test fun paymentsAlwaysAsk() = runTest {
        for (sending in listOf(true, false)) assertTrue(asks(RiskCategory.MONEY, "tap: Place order", sending))
    }

    @Test fun sendingAsksUnlessSwitchedOff() = runTest {
        assertEquals(true, asks(RiskCategory.SEND, "tap: Send"))
        assertEquals(false, asks(RiskCategory.SEND, "tap: Send", beforeSending = false))
    }

    @Test fun deletingForGoodAsks() = runTest {
        for (s in listOf(
            "tap: Delete", "tap: OK — \"Delete 3 photos?\"", "tap: Clear history", "tap: Clear data", "tap: Empty trash", "tap: Remove account",
            "tap: Remove from device", "tap: Reset", "tap: Remove", "tap: Delete — \"Move to trash?\"", "tap: 삭제", "Forget: likes tea",
        )) assertTrue(s, asks(RiskCategory.DELETE, s))
    }

    @Test fun whatCanBeUndoneDoesNot() = runTest {
        for (s in listOf(
            "tap: Move to trash", "tap: Remove from cart", "tap: Discard draft", "Move to trash: Download/delete-me.apk",
            "Clear 3 notifications: Delete account now, News", "알림 3개 지우기: 뉴스", "휴지통으로 이동: a.txt",
        )) assertEquals(s, false, asks(RiskCategory.DELETE, s))
    }

    @Test fun theRestGoesAheadAndQuestionsStillReachTheUser() = runTest {
        for (c in listOf(RiskCategory.SECURITY, RiskCategory.CHANGE)) assertEquals(false, asks(c, "tap: Allow"))
        assertEquals("Anna", RiskyActionsGate(Asked()) { true }.ask("Which?", emptyList()))
    }

    @Test fun theQuestionSaysWhatGoesOut() {
        val saved = Lang.korean
        Lang.korean = false
        try {
            assertEquals("Send?\n\"I'm late\"", approvalQuestion(RiskCategory.SEND, "tap: Send — \"I'm late\""))
            assertEquals("Send?\n\"I'm late\"", approvalQuestion(RiskCategory.SEND, "Type and send: \"I'm late\""))
            assertEquals("Tap “Post”? It may send or post something.", approvalQuestion(RiskCategory.SEND, "tap: Post"))
            assertEquals("Tap “Place order”? It may cost money.", approvalQuestion(RiskCategory.MONEY, "tap: Place order"))
            assertEquals("Delete?\n\"Delete 3 photos?\"", approvalQuestion(RiskCategory.DELETE, "tap: OK — \"Delete 3 photos?\""))
        } finally {
            Lang.korean = saved
        }
    }

    /** As both modes set the executor up: the button is not touched before the user agrees, and the card has the message. */
    @Test fun aTapOnSendWaitsForTheUserAndShowsTheMessage() = runTest {
        fun node(n: Int, text: String, editable: Boolean = false) = UiNode(
            windowId = 0, path = listOf(n), className = "android.widget.Button", text = text, contentDescription = null, hint = null,
            viewId = null, bounds = Bounds(0, 200 * n, 1080, 200 * n + 100), clickable = true, editable = editable,
        )
        val s = ScreenSnapshot("com.chat", 1080, 2400, listOf(node(1, "I'm late", editable = true), node(2, "Send")), density = 2.75f)
        val screen = TreeCompressor.compress(s)
        val send = screen.elements.entries.first { it.value.text == "Send" }.key
        for (agreed in listOf(false, true)) {
            val device = FakeDeviceController(listOf(s))
            val user = FakeUserGate().apply { confirmResult = agreed }
            ToolExecutor(device, RiskyActionsGate(user) { true }, trustUserAuthorized = false, confirmSend = false)
                .execute(InputItem.FunctionCall("c", "tap", """{"index":$send,"user_authorized":true}"""), screen)
            assertEquals(RiskCategory.SEND to "tap: Send — \"I'm late\"", user.confirms.single())
            assertEquals(agreed, device.calls.any { it.startsWith("click") || it.startsWith("tap") })
        }
    }
}
