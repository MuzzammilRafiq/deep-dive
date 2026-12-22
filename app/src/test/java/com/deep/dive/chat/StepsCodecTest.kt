package com.deep.dive.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StepsCodecTest {
    @Test
    fun roundTrips() {
        val steps = listOf(StepLog("검색", "탭했어요.", "검색 결과가 나타났어요."), StepLog("탭: 설정", "결과를 확인할 수 없었어요."), StepLog("say \"hi\", ok"))
        assertEquals(steps, StepsCodec.decode(StepsCodec.encode(steps)))
        assertEquals("[]", StepsCodec.encode(emptyList()))
    }

    @Test fun readsLegacyRowsAndKeepsValidSummariesWhenDetailsAreUnknown() {
        val raw = """["탭",{"text":"A","detail":"Done","future":true},{"text":"B","detail":{}},null,4,{},{"text":"C"}]"""
        assertEquals(listOf(StepLog("탭"), StepLog("A", "Done"), StepLog("B"), StepLog("C")), StepsCodec.decode(raw))
        assertEquals("""["old"]""", StepsCodec.encode(listOf(StepLog("old"))))
    }

    @Test
    fun corruptValueReadsAsNoSteps() {
        assertTrue(StepsCodec.decode("{not json").isEmpty())
        assertTrue(StepsCodec.decode("{\"a\":1}").isEmpty())
        assertTrue(StepsCodec.decode("").isEmpty())
        assertTrue(StepsCodec.decode(null).isEmpty())
    }

    @Test fun savedRowsKeepRepeatedPlanUpdatesInOrder() {
        val plan = StepLog("Plan · Adjust volume", "Done · Find speaker\nIn progress · Adjust volume")
        val steps = listOf(StepLog("Wait for speaker"), plan, StepLog("Set media volume", "The phone reported 53%."), plan)
        assertEquals(steps, StepsCodec.decode(StepsCodec.encode(steps)))
    }
}
