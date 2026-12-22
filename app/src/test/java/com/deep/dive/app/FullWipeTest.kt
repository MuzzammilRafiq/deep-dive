package com.deep.dive.app

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class FullWipeTest {
    @Test fun everyPartRunsAndFailuresAreReported() = runTest {
        // One broken store never keeps the rest, and the result says what could not be wiped.
        val ran = mutableListOf<String>()
        val failed = FullWipe.runParts(
            listOf(
                "대화" to { ran += "대화" },
                "기억" to { throw IllegalStateException("disk") },
                "사용량" to { ran += "사용량" },
            ),
        )
        assertEquals(listOf("대화", "사용량"), ran)
        assertEquals(listOf("기억"), failed)
        assertEquals("모든 대화와 기억을 지웠어요", FullWipe.resultText(emptyList()))
        assertEquals("일부를 지우지 못했어요: 기억, 사용량", FullWipe.resultText(listOf("기억", "사용량")))
    }
}
