package com.deep.dive.app

import com.deep.dive.chat.StepLog
import org.junit.Assert.assertEquals
import org.junit.Test

class RunStepsTest {
    @Test fun observationsAreKeptBesideTheAppsOwnLinesOnTheMatchingAction() {
        val snapshots = mutableListOf<List<StepLog>>()
        val run = RunSteps { snapshots += it }
        run.append("Tap Search", 1)
        run.append("Me: go on")
        run.result(1, "Tapped Search.", "Couldn't confirm the outcome.")
        val beforeObservation = snapshots.last()
        run.append("Tap Search", 2)
        run.result(2, "Declined.", null)
        run.observed(1, "A list of results appeared.")
        run.observed(2, "It was deleted.")
        run.observed(1, "A second observation.")

        assertEquals("Tapped Search. Couldn't confirm the outcome.", beforeObservation.first().detail)
        val expected = listOf(
            StepLog("Tap Search", "Tapped Search. Couldn't confirm the outcome.", "A list of results appeared."),
            StepLog("Me: go on"),
            StepLog("Tap Search", "Declined."),
        )
        assertEquals(expected, snapshots.last())
        assertEquals(expected, run.finish())
    }

    @Test fun completingARunFinalizesOnlyPendingActionsAndRejectsLateEvents() {
        val snapshots = mutableListOf<List<StepLog>>()
        val run = RunSteps { snapshots += it }
        run.append("첫 단계", 1)
        run.result(1, "동작을 요청했어요.", "결과를 확인할 수 없었어요.")
        run.append("두 번째 단계", 2)
        run.append("이어서")
        assertEquals("결과를 기다리고 있어요.", snapshots.last()[1].detail)
        val frozen = run.finish()
        assertEquals(
            listOf(
                StepLog("첫 단계", "동작을 요청했어요. 결과를 확인할 수 없었어요."),
                StepLog("두 번째 단계", "작업이 끝나 이 단계의 결과를 확인할 수 없었어요."),
                StepLog("이어서"),
            ),
            frozen,
        )
        val count = snapshots.size
        run.append("late")
        run.result(2, "late", null)
        run.observed(1, "late")
        assertEquals(count, snapshots.size)
    }
}
