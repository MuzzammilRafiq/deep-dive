package com.phoneuse.voice

import org.junit.Assert.*
import org.junit.Test

class AlarmTicketTest {
    @Test fun englishAndKoreanRequireExactFinalAnswers() {
        fun decide(text: String?, language: String = "en") = AlarmTicket("alarm").apply { begin() }.decide(text, language)
        assertEquals(true, decide("Approve alarm"))
        assertEquals(false, decide("cancel"))
        assertEquals(true, decide("알람 승인", "ko"))
        assertEquals(false, decide("취소", "ko"))
        assertNull(decide(null))
        assertNull(decide("do not approve alarm"))
        assertNull(decide("yes"))
        assertNull(decide("approve alarm", "ko"))
    }

    @Test fun correctedOrAlreadyAnsweredCardsNeverApprove() {
        val ticket = AlarmTicket("alarm")
        assertTrue(ticket.begin())
        assertFalse(ticket.begin())
        AlarmTicket.interrupt()
        assertNull(ticket.decide("approve alarm", "en"))
        val other = AlarmTicket("alarm")
        assertTrue(other.begin())
        assertNull(other.decide("noise", "en"))
        assertNull(other.decide("approve alarm", "en"))
    }
}
