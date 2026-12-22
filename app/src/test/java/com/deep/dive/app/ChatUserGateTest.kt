package com.deep.dive.app

import com.deep.dive.risk.RiskCategory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatUserGateTest {
    @Test
    fun cardsCarryTheAskingRunsConversation() = runTest {
        val conversation: Long? = 5
        val gate = ChatUserGate { conversation }
        val asked = async { gate.ask("어느 쪽?", listOf("A")) }
        advanceUntilIdle()
        val card = gate.card.value!!
        assertEquals(5L, card.conversationId)
        gate.answer(card.id, "A")
        assertEquals("A", asked.await())
    }

    @Test
    fun confirmTrueOnAllow() = runTest {
        val gate = ChatUserGate()
        val allowed = async { gate.confirm(RiskCategory.MONEY, "결제 1만원") }
        advanceUntilIdle()
        val card = gate.card.value as ChatCard.Confirm
        assertEquals(RiskCategory.MONEY, card.category)
        assertEquals("결제 1만원", card.summary)
        gate.answer(card.id, "허용")
        assertTrue(allowed.await())
        assertNull(gate.card.value)

        val denied = async { gate.confirm(RiskCategory.DELETE, "삭제") }
        advanceUntilIdle()
        gate.answer(gate.card.value!!.id, "거부")
        assertFalse(denied.await())
    }

    @Test
    fun staleAnswerIgnored() = runTest {
        val gate = ChatUserGate()
        val first = async { gate.ask("q1", listOf("a", "b")) }
        advanceUntilIdle()
        val firstId = gate.card.value!!.id
        assertTrue(gate.answer(firstId, "a"))
        assertFalse(gate.answer(firstId, "b"))
        assertEquals("a", first.await())

        val second = async { gate.ask("q2", listOf("c")) }
        advanceUntilIdle()
        val card = gate.card.value as ChatCard.Ask
        assertEquals("q2", card.question)
        assertFalse(gate.answer(firstId, "b")) // a late tap on the old card
        gate.answer(card.id + 1, "x") // an id that was never issued
        advanceUntilIdle()
        assertTrue(second.isActive)
        assertEquals(card, gate.card.value)
        gate.answer(card.id, "c")
        assertEquals("c", second.await())
    }

    @Test
    fun cancelClearsCard() = runTest {
        val gate = ChatUserGate()
        val handOff = async { gate.handToUser("로그인해 주세요") }
        advanceUntilIdle()
        val card = gate.card.value as ChatCard.HandOff
        assertEquals("로그인해 주세요", card.reason)
        handOff.cancel()
        advanceUntilIdle()
        assertNull(gate.card.value)
        gate.answer(card.id, "완료") // answering a cancelled card is a no-op
        assertNull(gate.card.value)
    }
}
