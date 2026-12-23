package com.deep.dive.agent

import com.deep.dive.app.ChatUserGate
import com.deep.dive.model.InputItem
import com.deep.dive.risk.RiskCategory
import com.deep.dive.screen.Bounds
import com.deep.dive.screen.CompressedScreen
import com.deep.dive.screen.ScreenSnapshot
import com.deep.dive.screen.TreeCompressor
import com.deep.dive.screen.UiNode
import com.deep.dive.service.EdgeGuard
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.deep.dive.files.ExifInfo
import com.deep.dive.files.ExifReader
import com.deep.dive.files.FileTools
import com.deep.dive.i18n.Lang
import java.io.File

class ToolExecutorTest {
    private fun button(text: String, y: Int, password: Boolean = false, editable: Boolean = false) = UiNode(
        windowId = 0, path = listOf(y), className = "android.widget.Button", text = text,
        contentDescription = null, hint = null, viewId = null,
        bounds = Bounds(100, y, 300, y + 60), clickable = true, editable = editable, password = password,
    )

    private fun snap(vararg labels: String, pkg: String = "com.app") = ScreenSnapshot(
        pkg, 1080, 2400,
        labels.mapIndexed { i, l -> button(l, 100 + i * 100) },
    )

    private fun screenOf(s: ScreenSnapshot): CompressedScreen = TreeCompressor.compress(s)

    private fun call(name: String, args: String) = InputItem.FunctionCall("c1", name, args)

    private val base = snap("A", "B", "결제하기", "D")

    @Test fun tickingClockDoesNotProveThatTappingSearchWorked() = runTest {
        val before = snap("Search", "10:00")
        val after = snap("Search", "10:01")
        val (dev, _, ex) = setup(before, after)
        val result = ex.execute(call("tap", """{"index":1}"""), screenOf(before))
        assertTrue(result.fact is ActionFact.Dispatched)
        assertNotNull(result.fact.uncertain)
        assertTrue(result.fact.canObserve)
        assertEquals(2, dev.calls.count { it == "snapshot()" })
    }

    @Test fun aDispatchedTapIsReportedEvenWhenTheFollowingScreenReadLosesTheService() = runTest {
        val (dev, _, ex) = setup()
        dev.snapshotHook = { screen ->
            if (dev.calls.any { it.startsWith("tap(") }) throw ServiceUnavailableException()
            screen
        }
        val sent = mutableListOf<ActionFact>()
        val failure = runCatching { ex.execute(call("tap", """{"index":1}"""), screenOf(base)) { sent += it } }.exceptionOrNull()
        assertTrue(failure is ServiceUnavailableException)
        assertTrue(sent.single() is ActionFact.Dispatched)
        assertFalse(sent.single().canObserve)
        assertNotNull(sent.single().uncertain)
    }

    @Test fun aDeniedActionNeverPublishesADispatch() = runTest {
        val (_, gate, ex) = setup()
        gate.confirmResult = false
        val sent = mutableListOf<ActionFact>()
        val result = ex.execute(call("tap", """{"index":3}"""), screenOf(base)) { sent += it }
        assertTrue(sent.isEmpty())
        assertEquals(ActionFact.Declined, result.fact)
    }

    @Test fun failureReadingTheScreenKeepsTheAcceptedActionAndTheOriginalToolError() = runTest {
        val (dev, _, ex) = setup()
        dev.snapshotHook = { screen ->
            if (dev.calls.any { it.startsWith("tap(") }) error("private capture error")
            screen
        }
        val result = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertEquals("ERROR: private capture error", result.output)
        assertTrue(result.fact is ActionFact.Dispatched)
        assertNotNull(result.fact.uncertain)
        assertFalse(result.fact.detail().contains("private"))
        assertFalse(result.fact.canObserve)
    }

    @Test fun failureReadingTheFinalBatchScreenKeepsItsPartialCount() = runTest {
        val (dev, _, ex) = setup()
        dev.snapshotHook = { screen ->
            if (dev.calls.any { it.startsWith("tap(") }) error("unavailable")
            screen
        }
        val result = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"finish"}]}"""), screenOf(base),
        )
        assertEquals("ERROR: unavailable", result.output)
        val fact = result.fact as ActionFact.Batch
        assertEquals(1, fact.sent)
        assertEquals(2, fact.total)
        assertFalse(fact.canObserve)
    }

    @Test fun decliningTheFirstBatchActionSurvivesLosingTheFinalScreen() = runTest {
        val dev = FakeDeviceController(listOf(base))
        val gate = object : UserGate by FakeUserGate() {
            override suspend fun confirm(category: RiskCategory, summary: String): Boolean {
                dev.unavailable = true
                return false
            }
        }
        val facts = mutableListOf<ActionFact>()
        val batch = call("batch", """{"actions":[{"tool":"tap","args":{"index":3}}]}""")
        val failure = runCatching { ToolExecutor(dev, gate).execute(batch, screenOf(base)) { facts += it } }.exceptionOrNull()
        assertTrue(failure is ServiceUnavailableException)
        val fact = facts.single() as ActionFact.Batch
        assertEquals(0, fact.sent)
        assertEquals(1, fact.total)
        assertTrue(fact.detail().contains(ActionFact.Declined.detail()))
        assertTrue(dev.calls.none { it.startsWith("tap(") })
    }

    @Test fun losingTheReplacementScreenPreservesTheStaleTargetReason() = runTest {
        val changed = FakeDeviceController(listOf(snap("Replacement")))
        val dev = object : DeviceController by changed {
            override suspend fun screenImage(marks: List<ScreenMark>?, width: Int, height: Int): ScreenImage? =
                if (marks != null) throw ServiceUnavailableException() else changed.screenImage(null, width, height)
        }
        val facts = mutableListOf<ActionFact>()
        val executor = ToolExecutor(dev, FakeUserGate(), screenshots = true)
        val failure = runCatching {
            executor.execute(call("tap", """{"index":1}"""), screenOf(snap("Original"))) { facts += it }
        }.exceptionOrNull()
        assertTrue(failure is ServiceUnavailableException)
        assertEquals(listOf(ActionFact.TargetMissing), facts)
        assertTrue(changed.calls.none { it.startsWith("tap(") })
    }

    @Test fun abortingOrFailingTheCollectorStopsBeforeAnotherBatchAction() = runTest {
        val actions = """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"press_key","args":{"key":"home"}}]}"""
        val marker = IllegalStateException("collector failed")
        val (dev, _, ex) = setup()
        val failure = runCatching { ex.execute(call("batch", actions), screenOf(base)) { throw marker } }.exceptionOrNull()
        assertTrue(failure === marker)
        val first = kotlinx.coroutines.flow.flow {
            ex.execute(call("batch", actions), screenOf(base)) { emit(it) }
        }.first()
        assertEquals(1, (first as ActionFact.Batch).sent)
        assertTrue(dev.calls.none { it.startsWith("globalAction(") })
    }

    @Test fun submitFailureKeepsTheFactThatTextWasAlreadyEntered() = runTest {
        val form = ScreenSnapshot("com.app", 1080, 2400, listOf(button("Search", 100, editable = true)))
        val (dev, _, ex) = setup(form)
        val interim = mutableListOf<ActionFact>()
        val result = ex.execute(call("type_text", """{"index":1,"text":"private words","submit":true}"""), screenOf(form)) {
            interim += it
            dev.failAll = true // The following Enter fails after setText succeeded.
        }
        assertTrue(interim.single() is ActionFact.Dispatched)
        assertEquals(ActionFact.TextSubmitFailed, result.fact)
        assertFalse(result.fact.detail().contains("private words"))
    }

    @Test fun repeatKeyRequiresTheSameActualControlAndGesture() = runTest {
        val (_, _, ex) = setup()
        val first = ex.execute(call("tap", """{"index":1}"""), screenOf(base)).fact
        val second = ex.execute(call("tap", """{"index":1}"""), screenOf(base)).fact
        val other = ex.execute(call("tap", """{"index":2}"""), screenOf(base)).fact
        val hold = ex.execute(call("long_press", """{"index":2}"""), screenOf(base)).fact
        assertNotNull(first.repeatKey)
        assertTrue(first.repeatKey === second.repeatKey)
        assertFalse(second.repeatKey === other.repeatKey)
        assertFalse(other.repeatKey === hold.repeatKey)
    }

    @Test fun aCheckableControlChangingStateIsDirectEvidence() = runTest {
        val control = button("Wi-Fi", 100).copy(checkable = true, checked = false)
        val before = base.copy(roots = listOf(control))
        val after = before.copy(roots = listOf(control.copy(checked = true)))
        val (_, _, ex) = setup(before, after)
        val result = ex.execute(call("tap", """{"index":1}"""), screenOf(before))
        assertTrue(result.fact is ActionFact.Checked)
        assertNull(result.fact.uncertain)
    }

    @Test fun launchWithOnlyATipRetakesTheScreenOnce() = runTest {
        val tip = base.copy(roots = listOf(button("Tip", 150).copy(clickable = false)))
        val (dev, _, ex) = setup(tip, base)
        val result = ex.execute(call("open_app", """{"package":"com.app"}"""), null)
        assertEquals(2, dev.calls.count { it == "snapshot()" })
        assertEquals("A", result.screen!!.labels[1])
        val (still, _, again) = setup(tip)
        val popup = again.execute(call("open_app", """{"package":"com.app"}"""), null)
        assertEquals(2, still.calls.count { it == "snapshot()" })
        assertTrue(popup.output, "No actionable nodes" in popup.output)
        assertTrue(popup.output.endsWith(popup.screen!!.text))
    }

    @Test fun openAppVerifiesOnlyTheRequestedForegroundPackage() = runTest {
        val (_, _, ex) = setup(base)
        val requested = ex.execute(call("open_app", """{"package":"com.app"}"""), null).fact
        val other = ex.execute(call("open_app", """{"package":"com.other"}"""), null).fact
        assertEquals(ActionFact.AppVisible, requested)
        assertNotNull(other.uncertain)
    }

    @Test fun aToggleThatChangedDuringConfirmationIsNotCreditedToTheTap() = runTest {
        val control = button("결제하기", 100).copy(checkable = true)
        val before = base.copy(roots = listOf(control))
        val after = before.copy(roots = listOf(control.copy(checked = true)))
        val (dev, gate, ex) = setup(before, after)
        val result = ex.execute(call("tap", """{"index":1}"""), screenOf(before))
        assertEquals(1, gate.confirms.size)
        assertEquals(ActionFact.TargetChanged, result.fact)
        assertTrue(dev.calls.none { it.startsWith("tap(") })
    }

    private fun setup(
        vararg snaps: ScreenSnapshot = arrayOf(base),
    ): Triple<FakeDeviceController, FakeUserGate, ToolExecutor> {
        val dev = FakeDeviceController(snaps.toList())
        val gate = FakeUserGate()
        return Triple(dev, gate, ToolExecutor(dev, gate))
    }

    @Test fun tapByIndexTapsCenterAndReturnsNewScreen() = runTest {
        val after = snap("X", "Y", "Z")
        // The live read before the tap still shows base; then the screen after the tap.
        val (dev, _, ex) = setup(base, after)
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertTrue(dev.calls.contains("tap(200,130)"))
        assertTrue(r.output.startsWith("OK\n\n# Screen\n"))
        assertTrue(r.output.contains("\"X\""))
        assertNotNull(r.screen)
        assertNotNull(r.screenshot)
    }

    // An app can report a click as done and do nothing; the model was told OK and gave up on the right element.
    @Test fun aClickThatChangesNothingIsTriedOnceAsARealTouch() = runTest {
        val (dev, _, ex) = setup(base)
        dev.clickWorks = true
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertTrue(dev.calls.contains("click(A)"))
        assertEquals(1, dev.calls.count { it == "tap(200,130)" })
        assertTrue(r.output, r.output.startsWith("OK (no visible change)\n\n# Screen\n"))
    }

    @Test fun aClickThatWorksIsNotTouchedAgain() = runTest {
        val (dev, _, ex) = setup(base, snap("X", "Y", "Z"))
        dev.clickWorks = true
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertTrue(dev.calls.none { it.startsWith("tap(") })
        assertTrue(r.output.startsWith("OK\n\n# Screen\n"))
    }

    @Test fun aClickThatOnlyChangesANumberCountsAsAChange() = runTest {
        val (dev, _, ex) = setup(snap("수량", "1", "+"), snap("수량", "2", "+"))
        dev.clickWorks = true
        val r = ex.execute(call("tap", """{"index":3}"""), screenOf(snap("수량", "1", "+")))
        assertTrue(dev.calls.none { it.startsWith("tap(") })
        assertTrue(r.output, r.output.startsWith("OK\n\n# Screen\n"))
    }

    @Test fun aRealTouchThatChangesNothingSaysSoWithoutRepeating() = runTest {
        val (dev, _, ex) = setup(base)
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertEquals(1, dev.calls.count { it.startsWith("tap(") })
        assertTrue(r.output, r.output.startsWith("OK (no visible change)"))
    }

    // A replayed route has no risk judgment of its own: a weak keyword still asks, as the keywords alone decide.
    @Test fun aReplayedStepOnAWeakKeywordStillAsks() = runTest {
        val s = snap("주문", "B")
        val dev = FakeDeviceController(listOf(s))
        val gate = FakeUserGate().apply { confirmResult = false }
        val ex = ToolExecutor(dev, gate, inlineRisk = true)
        val actions = kotlinx.serialization.json.Json.parseToJsonElement("""[{"tool":"tap","args":{"target":"주문"}}]""") as kotlinx.serialization.json.JsonArray
        val r = ex.replayRoute(actions, screenOf(s))
        assertEquals(1, gate.confirms.size)
        assertTrue(r.output, r.output.contains("CANCELLED by user"))
        assertTrue(dev.calls.none { it.startsWith("tap(") })
    }

    // Two labels that match the same way are not one: a replay stops rather than tap the first (#63).
    @Test fun aReplayStopsWhenTwoLabelsMatchIgnoringCaseAndSpaces() = runTest {
        val s = snap("Ann A", "Anna")
        val dev = FakeDeviceController(listOf(s))
        val ex = ToolExecutor(dev, FakeUserGate())
        val actions = kotlinx.serialization.json.Json.parseToJsonElement("""[{"tool":"tap","args":{"target":"Anna"}}]""") as kotlinx.serialization.json.JsonArray
        val r = ex.replayRoute(actions, screenOf(s))
        assertTrue(r.output, r.output.contains("STOPPED"))
        assertTrue(dev.calls.none { it.startsWith("tap(") })
    }

    @Test fun aReplayFindsOnlyTheExactLabel() = runTest {
        val s = snap("예약하기", "B")
        val dev = FakeDeviceController(listOf(s))
        val ex = ToolExecutor(dev, FakeUserGate())
        val actions = kotlinx.serialization.json.Json.parseToJsonElement("""[{"tool":"tap","args":{"target":"예약"}}]""") as kotlinx.serialization.json.JsonArray
        val r = ex.replayRoute(actions, screenOf(s))
        assertTrue(r.output, r.output.contains("STOPPED: timed out waiting for"))
        assertTrue(dev.calls.none { it.startsWith("tap(") })
    }

    @Test fun tapUnknownIndexErrorsWithoutTapping() = runTest {
        val (dev, _, ex) = setup()
        val r = ex.execute(call("tap", """{"index":9}"""), screenOf(base))
        assertEquals("ERROR: no element [9]", r.output)
        assertEquals(ActionFact.Failed, r.fact)
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    @Test fun riskyTapAsksAndCancels() = runTest {
        val (dev, gate, ex) = setup()
        gate.confirmResult = false
        val r = ex.execute(call("tap", """{"index":3}"""), screenOf(base))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(ActionFact.Declined, r.fact)
        assertTrue(dev.calls.none { it.startsWith("tap") })
        assertEquals(1, gate.confirms.size)
        assertEquals(RiskCategory.MONEY, gate.confirms[0].first)
        assertEquals("tap: 결제하기", gate.confirms[0].second)
    }

    @Test fun sendWithUserAuthorizedSkipsConfirm() = runTest {
        val sendScreen = snap("보내기")
        val (dev, gate, ex) = setup(sendScreen)
        ex.execute(call("tap", """{"index":1,"user_authorized":true}"""), screenOf(sendScreen))
        assertTrue(gate.confirms.isEmpty())
        assertTrue(dev.calls.any { it.startsWith("tap") })

        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(sendScreen))
        assertEquals(1, gate.confirms.size)
        assertEquals(RiskCategory.SEND, gate.confirms[0].first)
        assertTrue(r.output.startsWith("OK"))
    }

    @Test fun sendConfirmCanBeDisabledButMoneyAndDeleteCannot() = runTest {
        val screen = snap("보내기", "결제하기", "삭제", "로그인")
        val dev = FakeDeviceController(listOf(screen))
        val gate = FakeUserGate()
        val ex = ToolExecutor(dev, gate, confirmSend = false)

        // A send the model wrote still asks with the switch off: only the user's own message can skip it.
        assertTrue(ex.execute(call("tap", """{"index":1}"""), screenOf(screen)).output.startsWith("OK"))
        assertEquals(RiskCategory.SEND, gate.confirms.single().first)
        gate.confirms.clear()
        val field = ScreenSnapshot("com.app", 1080, 2400, listOf(button("입력", 100, editable = true)))
        val typed = ToolExecutor(FakeDeviceController(listOf(field)), gate, confirmSend = false)
            .execute(call("type_text", """{"index":1,"text":"hi","submit":true}"""), screenOf(field))
        assertTrue(typed.output, typed.output.startsWith("OK"))
        assertEquals(RiskCategory.SEND, gate.confirms.single().first)
        gate.confirms.clear()

        // MONEY, DELETE and SECURITY still ask (the user's always-confirm scope).
        gate.confirmResult = false
        for (i in 2..4) {
            assertEquals("CANCELLED by user", ex.execute(call("tap", """{"index":$i}"""), screenOf(screen)).output)
        }
        assertEquals(listOf(RiskCategory.MONEY, RiskCategory.DELETE, RiskCategory.SECURITY), gate.confirms.map { it.first })

        // A run whose text the user did not write (a card button) still asks before sending.
        val cardGate = FakeUserGate().apply { confirmResult = false }
        val card = ToolExecutor(FakeDeviceController(listOf(screen)), cardGate, trustUserAuthorized = false, confirmSend = false)
        assertEquals("CANCELLED by user", card.execute(call("tap", """{"index":1}"""), screenOf(screen)).output)
        assertEquals(RiskCategory.SEND, cardGate.confirms.single().first)
    }

    @Test fun textOnlySettingKeepsScreenshotsOut() = runTest {
        val sparse = snap("A")
        val ex = ToolExecutor(FakeDeviceController(listOf(sparse, sparse)), FakeUserGate(), screenshots = false)
        assertNull(ex.observe().screenshot)
        assertTrue(ex.execute(call("screenshot", "{}"), null).output.startsWith("ERROR: screenshots are off"))
    }

    @Test fun suggestedRunIsTaintedFromItsFirstStep() = runTest {
        // A side-button suggestion's prompt was written from screen text. AgentRunner marks the run
        // third-party before its first step, so a search typed or a link opened from it runs under taint and a
        // later send still asks, with the "보내기 전 확인" switch off and the run otherwise user-trusted.
        val search = ScreenSnapshot(
            "com.app", 1080, 2400,
            listOf(button("", 100, editable = true).copy(hint = "검색"), button("보내기", 200)),
        )
        val dev = FakeDeviceController(List(6) { search })
        val gate = FakeUserGate().apply { confirmResult = false }
        val ex = ToolExecutor(dev, gate, confirmSend = false).also { it.markThirdParty() }
        assertTrue(ex.thirdPartySeen)

        val typed = ex.execute(call("type_text", """{"index":1,"text":"cats","submit":true}"""), screenOf(search))
        assertTrue(typed.output, typed.output.startsWith("OK"))
        val opened = ex.execute(call("open_uri", """{"uri":"https://example.com"}"""), screenOf(search))
        assertTrue(opened.output, opened.output.startsWith("OK"))
        assertTrue(ex.thirdPartySeen)

        assertEquals("CANCELLED by user", ex.execute(call("tap", """{"index":2}"""), screenOf(search)).output)
        assertEquals(RiskCategory.SEND, gate.confirms.single().first)
    }

    @Test fun historyTaintedRunIgnoresUserAuthorized() = runTest {
        val sendScreen = snap("보내기")
        val dev = FakeDeviceController(listOf(sendScreen))
        val gate = FakeUserGate().apply { confirmResult = false }
        val ex = ToolExecutor(dev, gate, historyTainted = true)
        val r = ex.execute(call("tap", """{"index":1,"user_authorized":true}"""), screenOf(sendScreen))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(RiskCategory.SEND, gate.confirms.single().first)
        assertTrue(dev.calls.none { it.startsWith("tap") })
        assertTrue(ex.thirdPartySeen)
    }

    @Test fun cardOriginatedRunIgnoresUserAuthorized() = runTest {
        val sendScreen = snap("보내기")
        val dev = FakeDeviceController(listOf(sendScreen))
        val gate = FakeUserGate().apply { confirmResult = false }
        val ex = ToolExecutor(dev, gate, trustUserAuthorized = false)
        val r = ex.execute(call("tap", """{"index":1,"user_authorized":true}"""), screenOf(sendScreen))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(RiskCategory.SEND, gate.confirms.single().first)
        assertTrue(dev.calls.none { it.startsWith("tap") })

        val field = ScreenSnapshot("com.app", 1080, 2400, listOf(button("입력", 100, editable = true)))
        val dev2 = FakeDeviceController(listOf(field))
        val gate2 = FakeUserGate().apply { confirmResult = false }
        val ex2 = ToolExecutor(dev2, gate2, trustUserAuthorized = false)
        val r2 = ex2.execute(
            call("type_text", """{"index":1,"text":"hi","submit":true,"user_authorized":true}"""),
            screenOf(field),
        )
        assertEquals("CANCELLED by user", r2.output)
        assertEquals(RiskCategory.SEND, gate2.confirms.single().first)
    }

    @Test fun passwordFieldRefused() = runTest {
        val pw = ScreenSnapshot("com.app", 1080, 2400, listOf(button("PW", 100, password = true, editable = true)))
        val (dev, _, ex) = setup(pw)
        val r = ex.execute(call("type_text", """{"index":1,"text":"secret"}"""), screenOf(pw))
        assertEquals("ERROR: password field — use hand_to_user", r.output)
        assertFalse(r.fact.detail().contains("secret"))
        assertTrue(dev.calls.none { it.startsWith("setText") })
    }

    @Test fun openAppFreshStartsTheAppOver() = runTest {
        val (dev, _, ex) = setup()
        ex.execute(call("open_app", """{"package":"com.korail.talk","fresh":true}"""), screenOf(base))
        ex.execute(call("open_app", """{"package":"com.korail.talk"}"""), screenOf(base))
        assertEquals(listOf("launchApp(com.korail.talk, fresh)", "launchApp(com.korail.talk)"), dev.calls.filter { it.startsWith("launchApp") })
    }

    @Test fun openAppByName() = runTest {
        val (dev, _, ex) = setup()
        dev.apps = listOf(AppInfo("com.android.settings", "설정"), AppInfo("com.x", "Other"))
        val r = ex.execute(call("open_app", """{"name":"설정"}"""), screenOf(base))
        assertTrue(dev.calls.contains("launchApp(com.android.settings)"))
        assertTrue(r.output.startsWith("OK"))

        val missing = ex.execute(call("open_app", """{"name":"nothing"}"""), screenOf(base))
        assertEquals("ERROR: app not found: nothing", missing.output)
    }

    @Test fun batchRunsInOrderAndStopsOnError() = runTest {
        val (dev, _, ex) = setup()
        val ok = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"press_key","args":{"key":"back"}}]}"""),
            screenOf(base),
        )
        assertTrue(ok.output.startsWith("1. tap: OK\n2. press_key: OK\n\n# Screen\n"))
        assertTrue(dev.calls.indexOf("tap(200,130)") < dev.calls.indexOf("globalAction(BACK)"))

        dev.calls.clear()
        val err = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":9}},{"tool":"press_key","args":{"key":"back"}}]}"""),
            screenOf(base),
        )
        assertTrue(err.output.startsWith("1. tap: ERROR: no element [9]"))
        assertFalse(err.output.contains("2. press_key"))
        assertTrue(dev.calls.none { it.startsWith("globalAction") })
    }

    @Test fun batchStopsWhenScreenChanges() = runTest {
        val changed = snap("A", "ZZZ", "결제하기", "D")
        val (dev, _, ex) = setup(changed)
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"tap","args":{"index":2}}]}"""),
            screenOf(base),
        )
        assertTrue(r.output.contains("2. tap: STOPPED: screen changed at step 2"))
        val fact = r.fact as ActionFact.Batch
        assertEquals(1, fact.sent)
        assertEquals(2, fact.total)
        assertFalse(fact.canObserve)
        assertEquals(1, dev.calls.count { it.startsWith("tap") })
    }

    @Test fun aScreenshotInAnAppThatBlocksCaptureIsRefusedAsProtected() = runTest {
        val (dev, _, ex) = setup()
        dev.screenshotResult = null
        val r = ex.execute(call("screenshot", "{}"), screenOf(base))
        assertTrue(r.output, r.output.startsWith("STOPPED") && r.output.contains(ToolExecutor.PROTECTED))
        assertNull(r.screenshot)
        assertEquals(ActionFact.ScreenUnavailable, r.fact)
    }

    @Test fun anAppThatBlocksCaptureIsNeitherReadNorTouched() = runTest {
        val (dev, _, ex) = setup()
        dev.screenshotResult = null
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertTrue(r.output, r.output.contains(ToolExecutor.PROTECTED))
        assertFalse(r.output, r.output.contains("[1]"))
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    @Test fun leavingAProtectedAppStillWorksAndItIsCheckedOncePerRun() = runTest {
        val (dev, _, ex) = setup()
        dev.screenshotResult = null
        val first = ex.execute(call("press_key", """{"key":"back"}"""), screenOf(base))
        assertTrue(dev.calls.any { it.startsWith("globalAction") })
        assertTrue(first.output, first.output.contains(ToolExecutor.PROTECTED))
        val probes = dev.calls.count { it == "screenshot()" }
        assertEquals(2, probes) // one capture and one retry
        ex.execute(call("press_key", """{"key":"back"}"""), screenOf(base))
        assertEquals(probes, dev.calls.count { it == "screenshot()" })
    }

    @Test fun anAppThatAllowsCaptureIsOperatedAsUsual() = runTest {
        val (dev, _, ex) = setup()
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertFalse(r.output, r.output.contains(ToolExecutor.PROTECTED))
        assertTrue(dev.calls.any { it.startsWith("tap") })
    }

    @Test fun everyScreenComesWithAScreenshotTaggingWhatCanBeActedOn() = runTest {
        val (dev, _, ex) = setup(base)
        val r = ex.execute(call("press_key", """{"key":"home"}"""), screenOf(base))
        assertNotNull(r.screenshot)
        // One capture serves both the model and the protected-app check.
        assertEquals(1, dev.calls.count { it == "screenshot()" })
        assertEquals(listOf(1, 2, 3, 4), dev.marks.single().map { it.index })
        assertEquals(base.roots.first().bounds, dev.marks.single().first().bounds)

        // A screen with nothing to act on tags every listed element instead.
        val plain = ScreenSnapshot("com.app", 1080, 2400, listOf(base.roots.first().copy(clickable = false)))
        val (dev2, _, ex2) = setup(plain)
        ex2.execute(call("press_key", """{"key":"home"}"""), screenOf(base))
        assertEquals(listOf(1), dev2.marks.single().map { it.index })
    }

    @Test fun aProtectedAppIsNotCapturedAgainOnceKnown() = runTest {
        val (dev, _, ex) = setup()
        dev.screenshotResult = null
        ex.execute(call("press_key", """{"key":"back"}"""), screenOf(base))
        val shots = dev.calls.count { it == "screenshot()" }
        ex.execute(call("press_key", """{"key":"back"}"""), screenOf(base))
        assertEquals(shots, dev.calls.count { it == "screenshot()" })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aFailedScreenReadWithholdsTheViewAndAsksForGetScreenInBothModes() = runTest {
        for (images in listOf(true, false)) {
            for (tool in listOf("get_screen", "wait", "screenshot")) {
                if (!images && tool == "screenshot") continue
                val device = FakeDeviceController(listOf(base, snap("Private panel")))
                val executor = ToolExecutor(device, FakeUserGate(), screenshots = images)
                val seen = executor.observe().screen
                device.screenshotResult = null
                val time = testScheduler.currentTime
                val result = executor.execute(call(tool, if (tool == "wait") """{"ms":0}""" else "{}"), seen)
                assertTrue(result.output, result.output.contains("get_screen"))
                assertFalse(result.output, result.output.contains(ToolExecutor.PROTECTED))
                assertFalse(result.output, result.output.contains("Private panel"))
                assertNull(result.screenshot)
                val masked = requireNotNull(result.screen)
                assertTrue(masked.elements.isEmpty() && masked.fullLabels.isEmpty())
                assertFalse(masked.text.contains("Private panel"))
                assertEquals("A failed capture in a previously visible app must stop immediately", time, testScheduler.currentTime)
                device.screenshotResult = byteArrayOf(1)
                val next = executor.execute(call("get_screen", "{}"), masked)
                assertTrue(next.output, next.output.contains("Private panel"))
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun getScreenReportsProtectionOnlyAfterTheDelayedRetryConfirmsIt() = runTest {
        val (device, _, executor) = setup()
        val seen = executor.observe().screen
        device.screenshotResult = null
        val time = testScheduler.currentTime
        val failed = executor.execute(call("get_screen", "{}"), seen)
        assertTrue(failed.output, failed.output.contains("get_screen"))
        assertEquals(time, testScheduler.currentTime)

        val confirmed = executor.execute(call("get_screen", "{}"), failed.screen)
        assertTrue(confirmed.output, confirmed.output.contains(ToolExecutor.PROTECTED))
        assertEquals(time + 400L, testScheduler.currentTime)
    }

    @Test fun aFailedRetryOnAnUnknownOrDifferentAppDoesNotConfirmProtection() = runTest {
        for (later in listOf(base.copy(packageName = null), base.copy(packageName = "other.app"))) {
            val (device, _, executor) = setup(base, later)
            device.screenshotResult = null
            val result = executor.observe()
            assertTrue(result.output, result.output.contains("get_screen"))
            assertFalse(result.output, result.output.contains(ToolExecutor.PROTECTED))
            assertTrue(requireNotNull(result.screen).captureBlocked)
        }
    }

    @Test fun aMaskedObservationCannotAuthorizeActionsUntilAFreshScreenIsShown() = runTest {
        for (images in listOf(true, false)) {
            val device = FakeDeviceController(listOf(base))
            val executor = ToolExecutor(device, FakeUserGate(), screenshots = images)
            val scroll = call("scroll", """{"direction":"down"}""")
            val batch = call("batch", """{"actions":[{"tool":"scroll","args":{"direction":"down"}}]}""")
            executor.observe()
            device.screenshotResult = null
            val masked = requireNotNull(executor.observe().screen)
            device.screenshotResult = byteArrayOf(1)
            device.calls.clear()
            for (action in listOf(scroll, batch)) {
                val stopped = executor.execute(action, masked)
                assertTrue(stopped.output, stopped.output.contains("get_screen"))
                assertFalse(stopped.output, stopped.output.contains(ToolExecutor.PROTECTED))
                assertNull(stopped.screenshot)
            }
            assertTrue(device.calls.toString(), device.calls.isEmpty())

            val read = if (images) "screenshot" else "get_screen"
            val visible = requireNotNull(executor.execute(call(read, "{}"), masked).screen)
            val resumed = executor.execute(scroll, visible)
            assertTrue(resumed.output, resumed.output.startsWith("OK"))
            assertEquals(1, device.calls.count { it == "scroll(screen,down)" })
        }
    }

    @Test fun aSuccessfulCaptureRetryReturnsTheFreshTreeAndItsMatchingImage() = runTest {
        for (images in listOf(true, false)) {
            val old = snap("Earlier window")
            val fresh = snap("Current window")
            val device = FakeDeviceController(listOf(old, fresh))
            device.snapshotHook = { screen ->
                device.screenshotResult = if (screen === old) null else byteArrayOf(7)
                screen
            }
            val result = ToolExecutor(device, FakeUserGate(), screenshots = images).observe()
            assertTrue(result.output, result.output.contains("Current window"))
            assertFalse(result.output.contains("Earlier window"))
            assertEquals(images, result.screenshot != null)
            assertEquals(2, device.calls.count { it == "screenshot()" })
        }
    }

    @Test fun standaloneAndBatchedScreenActionsRespectTheLiveCaptureInBothModes() = runTest {
        for (images in listOf(true, false)) {
            for (batched in listOf(true, false)) {
                val device = FakeDeviceController(listOf(base, snap("Changed view")))
                val executor = ToolExecutor(device, FakeUserGate(), screenshots = images)
                val seen = executor.observe().screen
                device.screenshotResult = null
                val action = if (batched) call("batch", """{"actions":[{"tool":"scroll","args":{"direction":"down"}}]}""")
                    else call("scroll", """{"direction":"down"}""")
                val result = executor.execute(action, seen)
                assertTrue(result.output, result.output.contains("get_screen"))
                assertFalse(device.calls.any { it.startsWith("scroll(") })
            }
        }
    }

    @Test fun aConfirmationCannotAuthorizeANewlyProtectedView() = runTest {
        val device = FakeDeviceController(listOf(base))
        val gate = object : UserGate by FakeUserGate() {
            override suspend fun confirm(category: RiskCategory, summary: String): Boolean {
                device.screenshotResult = null
                return true
            }
        }
        val executor = ToolExecutor(device, gate)
        val seen = executor.observe().screen
        val result = executor.execute(call("tap", """{"index":3}"""), seen)
        assertTrue(result.output, result.output.contains("get_screen"))
        assertTrue(device.calls.none { it.startsWith("tap(") })
    }

    @Test fun batchStopsOnAProtectedScreenBeforeLookingForTheNextLabel() = runTest {
        for (images in listOf(true, false)) {
            val device = FakeDeviceController(listOf(base, snap("Private panel")))
            val executor = ToolExecutor(device, FakeUserGate(), screenshots = images)
            val seen = executor.observe().screen
            device.snapshotHook = { screen -> screen.also { device.screenshotResult = null } }
            val result = executor.execute(call("batch", """{"actions":[{"tool":"wait","args":{"ms":0}},{"tool":"tap","args":{"target":"Private panel"}}]}"""), seen)
            assertTrue(result.output, result.output.startsWith("1. wait: OK"))
            assertTrue(result.output, result.output.contains("get_screen"))
            assertFalse(result.output.contains("Private panel"))
            assertTrue(device.calls.none { it.startsWith("tap(") })
        }
    }

    @Test fun finishSetsSummary() = runTest {
        val (_, _, ex) = setup()
        val r = ex.execute(call("finish", """{"summary":"done it"}"""), screenOf(base))
        assertEquals("OK", r.output)
        assertEquals("done it", r.finishedSummary)
    }

    @Test fun specsHaveUniqueNamesAndObjectSchemas() {
        val (_, _, ex) = setup()
        val names = ex.specs.map { it.name }
        assertEquals(names.toSet().size, names.size)
        assertEquals(
            setOf(
                "tap", "long_press", "type_text", "scroll", "swipe", "drag", "pinch", "rotate", "two_finger_swipe", "press_key", "open_app", "open_uri",
                "list_apps", "screenshot", "wait", "batch", "ask_user", "hand_to_user", "finish",
                "list_dir", "search_files", "file_info", "mkdir", "move_file", "move_files", "copy_file", "rename_file",
                "trash_files", "get_screen", "open_route", "delegate", "update_plan", "note_outcome",
            ),
            names.toSet(),
        )
        ex.specs.forEach { assertEquals("\"object\"", it.parameters["type"].toString()) }
    }

    @Test fun serviceUnavailablePropagates() = runTest {
        val (dev, _, ex) = setup()
        dev.unavailable = true
        try {
            ex.execute(call("tap", """{"index":1}"""), screenOf(base))
            throw AssertionError("expected ServiceUnavailableException")
        } catch (_: ServiceUnavailableException) {
        }
    }

    @Test fun otherDeviceExceptionBecomesError() = runTest {
        val (dev, _, ex) = setup()
        dev.throwOnTap = IllegalStateException("boom")
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertEquals("ERROR: boom", r.output)
    }

    @Test fun badArgumentsAndUnknownTool() = runTest {
        val (_, _, ex) = setup()
        assertTrue(ex.execute(call("tap", "{}"), screenOf(base)).output.startsWith("ERROR: invalid arguments"))
        assertTrue(ex.execute(call("tap", "not json"), screenOf(base)).output.startsWith("ERROR: invalid arguments"))
        assertEquals("ERROR: unknown tool nope", ex.execute(call("nope", "{}"), screenOf(base)).output)
    }

    @Test fun askUserAndListApps() = runTest {
        val (dev, gate, ex) = setup()
        gate.askResult = "yes"
        dev.apps = listOf(AppInfo("com.android.settings", "설정"), AppInfo("com.x", "Chrome"))
        assertEquals(
            "User answered: yes",
            ex.execute(call("ask_user", """{"question":"q","options":["yes","no"]}"""), screenOf(base)).output,
        )
        assertEquals(
            "Chrome (com.x)",
            ex.execute(call("list_apps", """{"query":"chro"}"""), screenOf(base)).output,
        )
    }

    @Test fun moneyTapStillConfirmsWhenUserAuthorized() = runTest {
        val (_, gate, ex) = setup()
        gate.confirmResult = false
        val r = ex.execute(call("tap", """{"index":3,"user_authorized":true}"""), screenOf(base))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(1, gate.confirms.size)
    }

    @Test fun riskGateInsideBatchCancelsAndStops() = runTest {
        val (dev, gate, ex) = setup()
        gate.confirmResult = false
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":3}},{"tool":"press_key","args":{"key":"back"}}]}"""),
            screenOf(base),
        )
        assertTrue(r.output.startsWith("1. tap: CANCELLED by user"))
        assertEquals(1, gate.confirms.size)
        assertTrue(dev.calls.none { it.startsWith("tap") || it.startsWith("globalAction") })
    }

    @Test fun riskGateOnTypeText() = runTest {
        val field = ScreenSnapshot("com.app", 1080, 2400, listOf(button("송금 금액", 100, editable = true)))
        val (dev, gate, ex) = setup(field)
        gate.confirmResult = false
        val r = ex.execute(call("type_text", """{"index":1,"text":"1000"}"""), screenOf(field))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(RiskCategory.MONEY, gate.confirms[0].first)
        assertTrue(dev.calls.none { it.startsWith("setText") })
    }

    @Test fun riskGateOnCoordinateTap() = runTest {
        val (dev, gate, ex) = setup()
        gate.confirmResult = false
        val r = ex.execute(call("tap", """{"x":185,"y":138}"""), screenOf(base))
        assertEquals("CANCELLED by user", r.output)
        assertEquals("tap: 결제하기", gate.confirms[0].second)
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    @Test fun batchStaleCoordinatesAreCheckedAgainstRefreshedScreen() = runTest {
        // Planned on `base` where (200,330) is "C"; after step 1 that point is "결제하기".
        val planned = snap("A", "B", "C", "D")
        val after = snap("A", "B", "결제하기", "D")
        val (dev, gate, ex) = setup(after)
        gate.confirmResult = false
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"press_key","args":{"key":"back"}},{"tool":"tap","args":{"x":185,"y":138}}]}"""),
            screenOf(planned),
        )
        assertTrue(r.output.contains("2. tap: CANCELLED by user"))
        assertEquals("tap: 결제하기", gate.confirms[0].second)
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    @Test fun unlabeledConfirmSummaryHasNoNull() = runTest {
        val s = ScreenSnapshot("com.android.packageinstaller", 1080, 2400, listOf(button("", 100)))
        val (_, gate, ex) = setup(s)
        gate.confirmResult = false
        ex.execute(call("tap", """{"index":1}"""), screenOf(s))
        assertTrue(gate.confirms.isNotEmpty())
        assertFalse(gate.confirms[0].second.contains("null"))
    }

    @Test fun observeWaitsForIdleFirst() = runTest {
        val (dev, _, ex) = setup()
        ex.observe()
        assertEquals("waitForIdle()", dev.calls.first())
    }

    @Test fun typeTextOnNonEditableErrorsWithoutDeviceCall() = runTest {
        val (dev, _, ex) = setup()
        val r = ex.execute(call("type_text", """{"index":1,"text":"hi"}"""), screenOf(base))
        assertEquals(
            "ERROR: element [1] is not editable, so nothing was typed; if it opens a text field, tap it first, then type into that field",
            r.output,
        )
        assertTrue(dev.calls.none { it.startsWith("setText") || it.startsWith("tap") })
    }

    @Test fun pageSwipeOverSubmitOnlySkipsTheTouchWhenNativeScrollingSucceeds() = runTest {
        val submit = button("Submit", 300).copy(path = listOf(0, 1), bounds = Bounds(0, 200, 1080, 700))
        val list = button("", 0).copy(className = "ScrollView", path = listOf(0), clickable = false,
            scrollable = true, bounds = Bounds(0, 0, 1080, 2400), children = listOf(submit))
        val page = base.copy(roots = listOf(list))
        for (accept in listOf(true, false)) {
            val fake = FakeDeviceController(listOf(page))
            var attempts = 0
            val device = object : DeviceController by fake {
                override suspend fun scrollOnly(node: UiNode, direction: String): Boolean {
                    assertEquals("up", direction)
                    assertEquals(list, node)
                    attempts++
                    return accept
                }
            }
            val gate = FakeUserGate().apply { confirmResult = false }
            val result = ToolExecutor(device, gate).execute(
                call("swipe", """{"x1":500,"y1":200,"x2":500,"y2":850}"""), screenOf(page))
            assertEquals(result.output, 1, attempts)
            assertEquals(accept, result.output.startsWith("OK"))
            assertFalse(fake.calls.any { it.startsWith("swipe(") || it.startsWith("tap(") })
            if (accept) assertTrue(gate.confirms.isEmpty())
            else assertEquals(RiskCategory.SEND, gate.confirms.single().first)
        }
    }

    @Test fun aCorrectionDismissesAnObsoleteCardWithoutAnsweringOrSending() = runTest {
        for (call in listOf(call("tap", """{"index":3}"""),
            call("ask_user", """{"question":"Which?","options":["A","B"]}"""))) {
            val queue = SteeringQueue()
            val gate = ChatUserGate()
            val fake = FakeDeviceController(listOf(base))
            val executor = ToolExecutor(fake, gate, steering = queue)
            val pending = async { executor.execute(call, screenOf(base)) }
            val card = checkNotNull(gate.card.first { it != null })
            queue.post("Just summarize what you have")
            assertEquals(ActionFact.Interrupted, pending.await().fact)
            assertNull(gate.card.value)
            assertFalse(gate.answer(card.id, ChatUserGate.CONFIRM_YES))
            assertFalse(fake.calls.any { it.startsWith("tap(") || it.startsWith("click(") })
            assertTrue(queue.pending())
        }
    }

    @Test fun steeringStopsTheRestOfABatchWithoutRepeatingItsFirstStep() = runTest {
        val queue = SteeringQueue()
        val fake = FakeDeviceController(listOf(base))
        val device = object : DeviceController by fake {
            override suspend fun tap(x: Int, y: Int): Boolean {
                queue.post("Change direction")
                return fake.tap(x, y)
            }
        }
        val result = ToolExecutor(device, FakeUserGate(), steering = queue).execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"tap","args":{"index":2}}]}"""),
            screenOf(base))
        assertTrue(result.output, "new user instruction" in result.output)
        assertEquals(1, fake.calls.count { it.startsWith("tap(") })
        assertEquals(1, (result.fact as ActionFact.Batch).sent)
        assertTrue(queue.pending())
    }

    @Test fun shortSwipeIsGatedLikeATap() = runTest {
        val (dev, gate, ex) = setup()
        gate.confirmResult = false
        val r = ex.execute(call("swipe", """{"x1":185,"y1":138,"x2":194,"y2":142}"""), screenOf(base))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(RiskCategory.MONEY, gate.confirms[0].first)
        assertEquals("swipe: 결제하기", gate.confirms[0].second)
        assertTrue(dev.calls.none { it.startsWith("swipe") })

        // A long swipe from a harmless element goes; one from the pay button is judged too.
        val long = ex.execute(call("swipe", """{"x1":185,"y1":54,"x2":185,"y2":554}"""), screenOf(base))
        assertTrue(long.output.startsWith("OK"))
        assertEquals(1, gate.confirms.size)
        val slide = ex.execute(call("swipe", """{"x1":185,"y1":138,"x2":833,"y2":138}"""), screenOf(base))
        assertEquals("CANCELLED by user", slide.output)
        assertEquals(2, gate.confirms.size)
    }

    @Test fun pinchZoomsInOrOutAroundThePoint() = runTest {
        val (dev, gate, ex) = setup()
        assertTrue(ex.execute(call("pinch", """{"x":500,"y":375,"zoom":"in"}"""), screenOf(base)).output.startsWith("OK"))
        assertTrue(ex.execute(call("pinch", """{"x":500,"y":375,"zoom":"out"}"""), screenOf(base)).output.startsWith("OK"))
        assertEquals(listOf("pinch(540,900,in)", "pinch(540,900,out)"), dev.calls.filter { it.startsWith("pinch") })
        assertTrue(gate.confirms.isEmpty())
        assertEquals("ERROR: invalid arguments: zoom must be in or out", ex.execute(call("pinch", """{"x":500,"y":375,"zoom":"up"}"""), screenOf(base)).output)
    }

    @Test fun twoFingerGesturesUseScreenDirectionsAndReturnTheScreen() = runTest {
        val (dev, gate, ex) = setup()
        for ((direction, degrees) in listOf("clockwise" to 90, "counterclockwise" to -90)) {
            val result = ex.execute(call("rotate", """{"x":500,"y":375,"direction":"$direction","degrees":90}"""), screenOf(base))
            assertTrue(result.output, result.output.startsWith("OK — pivot (500, 375), finger starts (333, 375) and (667, 375)"))
            assertEquals(TwoFingerGesture.Rotation(540, 900, 180, degrees), dev.gestures.last().first)
            assertTrue(result.deviceTool)
            assertNotNull(result.screenshot)
        }
        val batch = ex.execute(call("batch", """{"actions":[{"tool":"two_finger_swipe","args":{"x1":500,"y1":375,"x2":333,"y2":313,"duration_ms":600}}]}"""), screenOf(base))
        assertTrue(batch.output, batch.output.startsWith("1. two_finger_swipe: OK"))
        assertEquals(TwoFingerGesture.Swipe(540, 900, 360, 751, 54) to 600L, dev.gestures.last())
        assertTrue(gate.confirms.isEmpty())
    }

    @Test fun batchReportsTheFittedRotationForANarrowTargetAtTheScreenEdge() = runTest {
        val (dev, _, ex) = setup()
        dev.gestureEdges = com.deep.dive.service.EdgeGuard.Edges(1080, 2400, 100, 120, 150)
        val result = ex.execute(call("batch", """{"actions":[{"tool":"rotate","args":{"x":1,"y":0,"direction":"clockwise","degrees":30,"spread":15}}]}"""), screenOf(base))
        assertEquals(TwoFingerGesture.Rotation(108, 128, 8, 30), dev.gestures.single().first)
        assertEquals("1. rotate: OK — pivot (100, 53), finger starts (93, 53) and (107, 53)", result.output.lineSequence().first())
    }

    @Test fun invalidAndUnseenGesturesDoNotTouchTheScreen() = runTest {
        val (dev, _, ex) = setup()
        for (args in listOf(
            """{"x":500,"y":375,"direction":"clockwise","degrees":0}""",
            """{"x":500,"y":375,"direction":"clockwise","degrees":181}""",
            """{"x":500,"y":375,"direction":"left","degrees":10}""",
            """{"x":500,"y":375,"direction":"clockwise","degrees":10,"spread":0}""",
            """{"x":500,"y":375,"direction":"clockwise","degrees":10,"spread":-1}""",
            """{"x":500,"y":375,"direction":"clockwise","degrees":10,"spread":3.5}""",
            """{"x":500,"y":375,"direction":"clockwise","degrees":10,"spread":"64"}""",
        )) assertTrue(ex.execute(call("rotate", args), screenOf(base)).output.startsWith("ERROR"))
        for (args in listOf(
            """{"x1":500,"y1":375,"x2":500,"y2":375}""",
            """{"x1":500,"y1":375,"x2":593,"y2":375,"duration_ms":0}""",
            """{"x1":500,"y1":375,"x2":593,"y2":375,"duration_ms":"slow"}""",
        )) assertTrue(ex.execute(call("two_finger_swipe", args), screenOf(base)).output.startsWith("ERROR"))
        val result = ex.execute(call("batch", """{"actions":[{"tool":"two_finger_swipe","args":{"x1":500,"y1":375,"x2":593,"y2":375}}]}"""), null)
        assertTrue(result.output, result.output.startsWith("STOPPED"))
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun eitherTouchOnAPayButtonRequiresOneConfirmationForTheGesture() = runTest {
        val (dev, gate, ex) = setup()
        gate.confirmResult = false
        // The pay button spans x=100..299. One contact hits it at 80/320, both do at 200.
        for (center in listOf(74, 296, 185)) {
            val result = ex.execute(call("rotate", """{"x":$center,"y":138,"direction":"clockwise","degrees":90,"spread":59}"""), screenOf(base))
            assertEquals("CANCELLED by user", result.output)
            assertEquals(RiskCategory.MONEY, gate.confirms.single().first)
            gate.confirms.clear()
        }
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun aLaterTwoFingerStepRejectsTheBatchBeforeItsFirstAction() = runTest {
        val (dev, _, ex) = setup(snap("New app", pkg = "other.app"))
        val result = ex.execute(call("batch", """{"actions":[{"tool":"press_key","args":{"key":"back"}},{"tool":"two_finger_swipe","args":{"x1":500,"y1":375,"x2":648,"y2":392}}]}"""), screenOf(base))
        assertTrue(result.output, result.output.contains("must be the first step"))
        assertTrue(dev.calls.none { it.startsWith("globalAction(") })
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun swipeWithTwoDifferentSensitiveTargetsShowsBothOnOneCard() = runTest {
        val pay = button("결제하기", 300).copy(bounds = Bounds(465, 300, 510, 360))
        val send = button("보내기", 300).copy(path = listOf(2), bounds = Bounds(570, 300, 610, 360))
        val screen = base.copy(roots = listOf(pay, send))
        val dev = FakeDeviceController(listOf(screen))
        val gate = FakeUserGate()
        val ex = ToolExecutor(dev, gate, inlineRisk = true)
        ex.markThirdParty()
        gate.confirmResult = false
        val result = ex.execute(call("two_finger_swipe", """{"x1":500,"y1":138,"x2":685,"y2":138,"risk":"send","effect":"Submit this order"}"""), screenOf(screen))
        assertEquals("CANCELLED by user", result.output)
        val (category, summary) = gate.confirms.single()
        assertEquals(RiskCategory.MONEY, category)
        assertEquals(listOf("Submit this order", "two_finger_swipe: 결제하기", "two_finger_swipe: 보내기"), summary.lines())
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun changingAppsDuringGestureConfirmationDoesNotDispatch() = runTest {
        val (dev, gate, ex) = setup(base, snap("Other app", pkg = "another.app"))
        val result = ex.execute(call("rotate", """{"x":185,"y":138,"direction":"clockwise","degrees":90,"spread":59}"""), screenOf(base))
        assertTrue(result.output, result.output.startsWith("STOPPED"))
        assertEquals(1, gate.confirms.size)
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun rotationChecksTheFingerThatMovesInFromTheScreenEdge() = runTest {
        val control = button("결제하기", 300).copy(bounds = Bounds(155, 300, 170, 360))
        val screen = base.copy(roots = listOf(control))
        val (dev, gate, ex) = setup(screen)
        dev.gestureEdges = EdgeGuard.Edges(1080, 2400, 100, 0, 0)
        gate.confirmResult = false
        // Center 4 moves to 130. The right finger at 160 is over the control.
        val result = ex.execute(call("rotate", """{"x":4,"y":138,"degrees":90,"direction":"clockwise","spread":56}"""), screenOf(screen))
        assertEquals("CANCELLED by user", result.output)
        assertEquals(RiskCategory.MONEY, gate.confirms.single().first)
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun aReplacementControlAtTheSamePositionNeedsAFreshGesture() = runTest {
        val old = button("결제하기", 300).copy(viewId = "checkout_first")
        val before = base.copy(roots = listOf(old))
        val after = base.copy(roots = listOf(old.copy(viewId = "checkout_second")))
        val (dev, gate, ex) = setup(before, after)
        val result = ex.execute(call("rotate", """{"x":185,"y":138,"direction":"clockwise","degrees":90,"spread":59}"""), screenOf(before))
        assertEquals(1, gate.confirms.size)
        assertTrue(result.output, result.output.startsWith("STOPPED"))
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun aTwoFingerDeletionShowsBothContactsOnTheConfirmationCard() = runTest {
        val left = button("Delete item", 100).copy(bounds = Bounds(160, 100, 180, 160))
        val right = left.copy(path = listOf(2), bounds = Bounds(220, 100, 240, 160))
        val screen = base.copy(roots = listOf(left, right))
        val dev = FakeDeviceController(listOf(screen))
        val gate = FakeUserGate().apply { confirmResult = false }
        val ex = ToolExecutor(dev, gate, inlineRisk = true)
        ex.userSaid("Delete this item")
        val result = ex.execute(call("rotate", """{"x":185,"y":54,"direction":"clockwise","degrees":45,"spread":56,"risk":"delete","effect":"Delete this item","delete_scope":"requested_one"}"""), screenOf(screen))
        assertEquals("CANCELLED by user", result.output)
        val (category, summary) = gate.confirms.single()
        assertEquals(RiskCategory.DELETE, category)
        assertEquals(listOf("Delete this item", "rotate: Delete item (170, 130)", "rotate: Delete item (230, 130)"), summary.lines())
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun gestureCannotClaimAuthorizationToSend() = runTest {
        val screen = snap("보내기")
        val (dev, gate, ex) = setup(screen)
        gate.confirmResult = false
        val result = ex.execute(call("rotate", """{"x":185,"y":54,"direction":"clockwise","degrees":90,"spread":59,"user_authorized":true}"""), screenOf(screen))
        assertEquals("CANCELLED by user", result.output)
        assertEquals(RiskCategory.SEND, gate.confirms.single().first)
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun firstBatchedGestureRechecksTheScreenBeforeTouchingIt() = runTest {
        val (dev, _, ex) = setup()
        dev.snapshotHook = { dev.screenshotResult = null; it }
        val result = ex.execute(call("batch", """{"actions":[{"tool":"rotate","args":{"x":500,"y":375,"direction":"clockwise","degrees":90}}]}"""), screenOf(base))
        assertTrue(result.output, result.output.contains("1. rotate: STOPPED"))
        assertFalse(result.output, result.output.contains("결제하기"))
        assertNull(result.screenshot)
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun visualGestureIsUnavailableInHelperBatch() = runTest {
        val (dev, _, ex) = setup()
        val result = ex.execute(call("batch", """{"actions":[{"tool":"rotate","args":{"x":500,"y":375,"direction":"clockwise","degrees":90}}]}"""), screenOf(base), fromHelper = true)
        assertTrue(result.output, result.output.contains("not allowed in batch"))
        assertTrue(dev.gestures.isEmpty())
    }

    @Test fun gestureEnteringSecureViewReturnsNoTextOrScreenshot() = runTest {
        val (dev, _, ex) = setup()
        val secureView = snap("Private view")
        dev.snapshotHook = { before ->
            if (dev.gestures.isEmpty()) before else {
                dev.screenshotResult = null
                secureView
            }
        }
        val result = ex.execute(call("rotate", """{"x":500,"y":375,"direction":"clockwise","degrees":45}"""), screenOf(base))
        assertEquals(1, dev.gestures.size)
        // The first failure after a visible screen is withheld as a capture failure (see #31); the view never leaks.
        assertTrue(result.output, result.output.contains("Screen capture failed"))
        assertFalse(result.output.contains("Private view"))
        assertTrue(result.fact is ActionFact.Dispatched)
        assertFalse(result.fact.canObserve)
        assertNotNull(result.fact.uncertain)
        assertNull(result.screenshot)
        val shots = dev.calls.count { it == "screenshot()" }
        dev.screenshotResult = byteArrayOf(1)
        val blocked = ex.execute(call("two_finger_swipe", """{"x1":278,"y1":167,"x2":417,"y2":167}"""), result.screen)
        assertTrue(blocked.output, blocked.output.startsWith("STOPPED"))
        assertEquals(shots, dev.calls.count { it == "screenshot()" })
        assertEquals(1, dev.gestures.size)
    }

    @Test fun batchStepAfterRotateRechecksCaptureOnIdenticalTree() = runTest {
        val (dev, _, ex) = setup()
        // The gesture leaves the tree unchanged, but the app stops allowing capture.
        dev.snapshotHook = { before -> if (dev.gestures.isNotEmpty()) dev.screenshotResult = null; before }
        val rotate = """{"tool":"rotate","args":{"x":500,"y":375,"direction":"clockwise","degrees":45}}"""
        val tap = """{"tool":"tap","args":{"index":1}}"""
        val result = ex.execute(call("batch", """{"actions":[$rotate,$tap]}"""), screenOf(base))
        assertEquals(1, dev.gestures.size)
        assertTrue(dev.calls.toString(), dev.calls.none { it.startsWith("tap(") })
        assertNull(result.screenshot)
    }

    @Test fun twoFingerConfirmationRechecksCaptureAfterCard() = runTest {
        val screen = base.copy(roots = listOf(button("결제하기", 300)))
        val dev = FakeDeviceController(listOf(screen))
        val gate = object : UserGate by FakeUserGate() {
            override suspend fun confirm(category: RiskCategory, summary: String): Boolean {
                dev.screenshotResult = null
                return true
            }
        }
        val result = ToolExecutor(dev, gate).execute(
            call("rotate", """{"x":185,"y":138,"direction":"clockwise","degrees":90,"spread":59}"""), screenOf(screen),
        )
        assertTrue(dev.gestures.isEmpty())
        assertTrue(result.output, result.output.contains("Screen capture failed"))
        assertFalse(result.output.contains("결제하기"))
        assertNull(result.screenshot)
    }

    @Test fun twoFingerGestureProbesCaptureOnceBeforeDispatch() = runTest {
        val (dev, _, ex) = setup()
        ex.execute(call("rotate", """{"x":500,"y":375,"direction":"clockwise","degrees":45}"""), screenOf(base))
        val beforeGesture = dev.calls.takeWhile { it != "executeTwoFinger()" }
        val afterLastRead = beforeGesture.drop(beforeGesture.lastIndexOf("snapshot()") + 1)
        assertEquals(beforeGesture.toString(), 1, afterLastRead.count { it == "screenshot()" })
    }

    @Test fun textOnlyGestureRechecksReturnedViewAndSubsequentBatchTargets() = runTest {
        val rotate = """{"tool":"rotate","args":{"x":500,"y":375,"direction":"clockwise","degrees":45}}"""
        val tap = """{"tool":"tap","args":{"target":"Private view"}}"""
        for (action in listOf(
            call("rotate", """{"x":500,"y":375,"direction":"clockwise","degrees":45}"""),
            call("batch", """{"actions":[$rotate]}"""),
            call("batch", """{"actions":[$rotate,$tap]}"""),
        )) {
            val dev = FakeDeviceController(listOf(base))
            val ex = ToolExecutor(dev, FakeUserGate(), screenshots = false)
            dev.snapshotHook = { before ->
                if (dev.gestures.isEmpty()) before else {
                    dev.screenshotResult = null
                    snap("Private view")
                }
            }
            val result = ex.execute(action, screenOf(base))
            assertEquals(1, dev.gestures.size)
            assertTrue(result.output, result.output.contains("Screen capture failed"))
            assertFalse(result.output, result.output.contains("Private view"))
            assertTrue(dev.calls.none { it.startsWith("tap(") })
            assertNull(result.screenshot)
        }
    }

    @Test fun shortSwipeInsideBatchIsGated() = runTest {
        val (dev, gate, ex) = setup()
        gate.confirmResult = false
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"swipe","args":{"x1":185,"y1":138,"x2":185,"y2":142}}]}"""),
            screenOf(base),
        )
        assertTrue(r.output.startsWith("1. swipe: CANCELLED by user"))
        assertEquals(RiskCategory.MONEY, gate.confirms[0].first)
        assertTrue(dev.calls.none { it.startsWith("swipe") })
    }

    @Test fun longLabelEndingInPayStillConfirms() = runTest {
        val s = snap("가".repeat(116) + "결제하기")
        val (dev, gate, ex) = setup(s)
        gate.confirmResult = false
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(s))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(RiskCategory.MONEY, gate.confirms[0].first)
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    private fun text(t: String, y: Int, window: Int = 0) = UiNode(
        windowId = window, path = listOf(y), className = "android.widget.TextView", text = t,
        contentDescription = null, hint = null, viewId = null, bounds = Bounds(100, y, 300, y + 60),
    )

    @Test fun tapCenterIsClippedToDisplay() = runTest {
        val partly = ScreenSnapshot(
            "com.app", 1080, 2400,
            listOf(button("A", 100), button("B", 200), button("C", 300).copy(bounds = Bounds(-200, 2300, 400, 2700))),
        )
        val (dev, _, ex) = setup(partly)
        ex.execute(call("tap", """{"index":3}"""), screenOf(partly))
        assertTrue(dev.calls.toString(), dev.calls.contains("tap(200,2350)"))
    }

    private fun at(label: String, path: Int, y: Int, editable: Boolean = false, clickable: Boolean = true) = UiNode(
        windowId = 0, path = listOf(path), className = "android.widget.Button", text = label,
        contentDescription = null, hint = null, viewId = null,
        bounds = Bounds(100, y, 300, y + 60), clickable = clickable, editable = editable,
    )

    @Test fun batchFollowsElementWhoseIndexShifted() = runTest {
        // The keyboard opens after typing and the app adds a suggestion row above everything.
        val planned = ScreenSnapshot("com.app", 1080, 2400, listOf(at("검색", 1, 100, editable = true), at("A", 2, 200), at("B", 3, 300)))
        val shifted = ScreenSnapshot(
            "com.app", 1080, 2400,
            listOf(at("추천 검색어", 0, 50, clickable = false), at("검색", 1, 150, editable = true), at("A", 2, 250), at("B", 3, 350)),
            keyboardVisible = true,
        )
        val (dev, _, ex) = setup(shifted)
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"type_text","args":{"index":1,"text":"x"}},{"tool":"tap","args":{"index":3}}]}"""),
            screenOf(planned),
        )
        assertTrue(r.output, r.output.startsWith("1. type_text: OK\n2. tap: OK"))
        assertTrue(dev.calls.toString(), dev.calls.contains("tap(200,380)")) // B's new centre, not A's
    }

    @Test fun batchStopsWhenElementAtPathHasNewLabel() = runTest {
        val planned = ScreenSnapshot("com.app", 1080, 2400, listOf(at("A", 1, 100), at("B", 2, 200)))
        val replaced = ScreenSnapshot("com.app", 1080, 2400, listOf(at("A", 1, 100), at("삭제", 2, 200)))
        val (dev, _, ex) = setup(replaced)
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"tap","args":{"index":2}}]}"""),
            screenOf(planned),
        )
        assertTrue(r.output.contains("2. tap: STOPPED: screen changed at step 2"))
        assertEquals(1, dev.calls.count { it.startsWith("tap") })
    }

    @Test fun genericConfirmUsesDialogContext() = runTest {
        val dialog = ScreenSnapshot(
            "com.gallery", 1080, 2400,
            listOf(
                text("사진을 삭제할까요?", 100),
                button("취소", 200),
                button("확인", 300),
                text("결제 내역", 400, window = 7), // another window: not part of the dialog context
            ),
        )
        val (dev, gate, ex) = setup(dialog)
        gate.confirmResult = false
        val r = ex.execute(call("tap", """{"index":3}"""), screenOf(dialog))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(RiskCategory.DELETE, gate.confirms[0].first)
        assertEquals("tap: 확인 — \"사진을 삭제할까요?\"", gate.confirms[0].second)
        assertTrue(dev.calls.none { it.startsWith("tap") })

        val plain = ScreenSnapshot("com.app", 1080, 2400, listOf(text("설정이 저장됩니다", 100), button(" OK ", 200)))
        val (dev2, gate2, ex2) = setup(plain)
        val r2 = ex2.execute(call("tap", """{"index":2}"""), screenOf(plain))
        assertTrue(r2.output.startsWith("OK"))
        assertTrue(gate2.confirms.isEmpty())
        assertTrue(dev2.calls.any { it.startsWith("tap") })
    }

    // ---- Task 5 -------------------------------------------------------------------------------

    @get:Rule val tmp = TemporaryFolder()

    private fun fileTools() = FileTools(tmp.root, object : ExifReader {
        override fun read(file: File): ExifInfo? = null
    })

    private fun withFiles(vararg snaps: ScreenSnapshot = arrayOf(base)): Triple<FakeDeviceController, FakeUserGate, ToolExecutor> {
        val dev = FakeDeviceController(snaps.toList())
        val gate = FakeUserGate()
        return Triple(dev, gate, ToolExecutor(dev, gate, fileTools()))
    }

    @Test fun trashAsksDeleteConfirmation() = runTest {
        val f = tmp.newFile("a.txt")
        val (_, gate, ex) = withFiles()
        val r = ex.execute(call("trash_files", """{"paths":["a.txt"]}"""), screenOf(base))
        assertEquals(1, gate.confirms.size)
        assertEquals(RiskCategory.DELETE, gate.confirms[0].first)
        assertEquals("휴지통으로 이동: a.txt", gate.confirms[0].second)
        assertFalse(r.output, r.output.startsWith("ERROR"))
        assertFalse(f.exists())
        assertEquals(ActionFact.ItemsTrashed(1, 1), r.fact)
        assertFalse(r.deviceTool)
    }

    @Test fun trashSummaryLimitsToFivePaths() = runTest {
        val names = (1..7).map { "f$it.txt".also { n -> tmp.newFile(n) } }
        val (_, gate, ex) = withFiles()
        val arr = names.joinToString(",") { "\"$it\"" }
        ex.execute(call("trash_files", """{"paths":[$arr]}"""), screenOf(base))
        assertEquals("휴지통으로 이동: f1.txt, f2.txt, f3.txt, f4.txt, f5.txt(외 2개)", gate.confirms[0].second)
    }

    @Test fun trashRetainsTheMovedCountWhenALaterItemFails() = runTest {
        val longName = "a".repeat(251) + ".txt"
        val first = File(tmp.newFolder("first"), longName).apply { writeText("first") }
        val second = File(tmp.newFolder("second"), longName).apply { writeText("second") }
        val (_, _, executor) = withFiles()
        val result = executor.execute(call("trash_files", """{"paths":["first/$longName","second/$longName"]}"""), null)
        assertTrue(result.output.startsWith("ERROR"))
        assertEquals(ActionFact.ItemsTrashed(1, 2), result.fact)
        assertFalse(first.exists())
        assertTrue(second.exists())
    }

    @Test fun trashSummaryLimitsToFivePathsInEnglish() = runTest {
        val saved = Lang.korean
        Lang.korean = false
        try {
            val names = (1..7).map { "f$it.txt".also { n -> tmp.newFile(n) } }
            val (_, gate, ex) = withFiles()
            val arr = names.joinToString(",") { "\"$it\"" }
            ex.execute(call("trash_files", """{"paths":[$arr]}"""), screenOf(base))
            assertEquals("Move to trash: f1.txt, f2.txt, f3.txt, f4.txt, f5.txt (+2 more)", gate.confirms[0].second)
        } finally {
            Lang.korean = saved
        }
    }

    @Test fun trashDeclinedDoesNothing() = runTest {
        val f = tmp.newFile("a.txt")
        val (_, gate, ex) = withFiles()
        gate.confirmResult = false
        val r = ex.execute(call("trash_files", """{"paths":["a.txt"]}"""), screenOf(base))
        assertEquals("DECLINED by user", r.output)
        assertEquals(ActionFact.Declined, r.fact)
        assertTrue(f.exists())
    }

    private val field = ScreenSnapshot("com.app", 1080, 2400, listOf(button("메시지 입력", 100, editable = true)))
    private fun fieldWith(text: String = "", hint: String? = null, viewId: String? = null) = ScreenSnapshot(
        "com.app", 1080, 2400,
        listOf(button(text, 100, editable = true).copy(hint = hint, viewId = viewId)),
    )

    private val searchField = fieldWith(hint = "검색")

    @Test fun aBatchsFirstLabelStepActsOnTheLiveScreen() = runTest {
        val seen = snap("A", "Buy")
        // Since the model read it, a banner pushed the button down.
        val live = ScreenSnapshot("com.app", 1080, 2400, listOf(button("Banner", 100), button("A", 200), button("Buy", 500)))
        val (dev, _, ex) = setup(live)
        val r = ex.execute(call("batch", """{"actions":[{"tool":"tap","args":{"target":"Buy"}}]}"""), screenOf(seen))
        assertTrue(r.output, r.output.startsWith("1. tap: OK"))
        assertTrue(dev.calls.toString(), dev.calls.contains("tap(200,530)"))
    }

    @Test fun typingIntoASendLabelledFieldShowsTheTextOnTheCard() = runTest {
        val composer = fieldWith(hint = "Send a message")
        val (dev, gate, ex) = setup(composer)
        gate.confirmResult = false
        val r = ex.execute(call("type_text", """{"index":1,"text":"내일 3시에 봬요","submit":true}"""), screenOf(composer))
        assertEquals("CANCELLED by user", r.output)
        val (category, summary) = gate.confirms.single()
        assertEquals(RiskCategory.SEND, category)
        assertTrue(summary, summary.contains("내일 3시에 봬요"))
        assertTrue(dev.calls.none { it.startsWith("setText") })
    }

    @Test fun aSendLabelledFieldShowsALongMessageWhole() = runTest {
        val composer = fieldWith(hint = "Send a message")
        val (_, gate, ex) = setup(composer)
        gate.confirmResult = false
        val text = "첫 줄입니다.\n" + "가".repeat(150) + "\n끝"
        ex.execute(call("type_text", """{"index":1,"text":${kotlinx.serialization.json.JsonPrimitive(text)},"submit":true}"""), screenOf(composer))
        assertTrue(gate.confirms.single().second, gate.confirms.single().second.contains(text))
    }

    @Test fun aFieldNamedAsAPasswordIsRefusedEvenWhenNotFlagged() = runTest {
        for ((hint, viewId) in listOf("비밀번호" to null, null to "com.bank:id/pin_input", "Password" to null, "암호 입력" to null)) {
            val f = fieldWith(hint = hint, viewId = viewId)
            val (dev, _, ex) = setup(f)
            val r = ex.execute(call("type_text", """{"index":1,"text":"1234"}"""), screenOf(f))
            assertTrue("$hint $viewId: ${r.output}", r.output.startsWith("ERROR: password field"))
            assertTrue(dev.calls.none { it.startsWith("setText") })
        }
        // Not a password field: a crypto search box, a shopping field.
        for (hint in listOf("암호화폐 검색", "Shopping list")) {
            val f = fieldWith(hint = hint)
            val (_, _, ex) = setup(f)
            val r = ex.execute(call("type_text", """{"index":1,"text":"btc"}"""), screenOf(f))
            assertTrue("$hint: ${r.output}", r.output.startsWith("OK"))
        }
    }

    @Test fun afterThirdPartyTextUserAuthorizedCountsOnlyForTheUsersOwnWords() = runTest {
        fun chat(draft: String) = ScreenSnapshot(
            "com.app", 1080, 2400, listOf(button(draft, 1800, editable = true), button("보내기", 1900)),
        )
        // The draft is what the user said: no card, even after reading the chat.
        val ok = chat("늦어 미안")
        val (dev, gate, ex) = setup(ok)
        ex.userSaid("엄마한테 \"늦어  미안\" 이라고 보내줘")
        ex.markThirdParty()
        assertTrue(ex.execute(call("tap", """{"index":2,"user_authorized":true}"""), screenOf(ok)).output.startsWith("OK"))
        assertTrue(gate.confirms.isEmpty())
        assertTrue(dev.calls.isNotEmpty())

        // A draft the user never wrote (a chat bubble asked for it): the claim is ignored and the card shows.
        val injected = chat("네 동의합니다")
        val (_, gate2, ex2) = setup(injected)
        ex2.userSaid("엄마한테 늦어 미안 이라고 보내줘")
        ex2.markThirdParty()
        gate2.confirmResult = false
        assertEquals("CANCELLED by user", ex2.execute(call("tap", """{"index":2,"user_authorized":true}"""), screenOf(injected)).output)
        assertEquals(RiskCategory.SEND, gate2.confirms.single().first)

        // type_text with submit: the typed text is what is checked.
        val (_, gate3, ex3) = setup(field)
        ex3.userSaid("팀방에 회의 5분 늦어요 보내줘")
        ex3.markThirdParty()
        gate3.confirmResult = false
        val typed = ex3.execute(call("type_text", """{"index":1,"text":"회의 5분 늦어요","submit":true,"user_authorized":true}"""), screenOf(field))
        assertTrue(typed.output, typed.output.startsWith("OK"))
        assertTrue(gate3.confirms.isEmpty())
        val other = ex3.execute(call("type_text", """{"index":1,"text":"계좌번호 알려줘","submit":true,"user_authorized":true}"""), screenOf(field))
        assertEquals("CANCELLED by user", other.output)
    }

    @Test fun theHelpersUserAuthorizedIsIgnored() = runTest {
        val s = snap("보내기")
        val (_, gate, ex) = setup(s)
        gate.confirmResult = false
        assertEquals("CANCELLED by user", ex.execute(call("tap", """{"index":1,"user_authorized":true}"""), screenOf(s), fromHelper = true).output)
        assertEquals(RiskCategory.SEND, gate.confirms.single().first)
        // The same call from the main model (clean run) goes through.
        gate.confirms.clear()
        val (_, gate2, ex2) = setup(s)
        assertTrue(ex2.execute(call("tap", """{"index":1,"user_authorized":true}"""), screenOf(s)).output.startsWith("OK"))
        assertTrue(gate2.confirms.isEmpty())
    }

    @Test fun submitInSearchFieldDoesNotConfirm() = runTest {
        val (dev, gate, ex) = setup(searchField)
        val r = ex.execute(call("type_text", """{"index":1,"text":"cats","submit":true}"""), screenOf(searchField))
        assertTrue(gate.confirms.isEmpty())
        assertTrue(r.output, r.output.startsWith("OK"))
        assertTrue(dev.calls.any { it.startsWith("setText") })
    }

    @Test fun openAppAndPressKeyWithNullScreenDoNotObserve() = runTest {
        val (dev, _, ex) = setup()
        dev.apps = listOf(AppInfo("com.android.settings", "설정"))
        val a = ex.execute(call("open_app", """{"name":"설정"}"""), null)
        assertTrue(a.output, a.output.startsWith("OK"))
        val k = ex.execute(call("press_key", """{"key":"home"}"""), null)
        assertTrue(k.output, k.output.startsWith("OK"))
        assertTrue(a.deviceTool && k.deviceTool)
        assertTrue(dev.calls.toString(), dev.calls.indexOf("launchApp(com.android.settings)") < 2)
    }

    @Test fun deviceFlagAlsoOnErrorResults() = runTest {
        val (_, _, ex) = setup()
        val r = ex.execute(call("tap", "{}"), screenOf(base))
        assertTrue(r.output.startsWith("ERROR"))
        assertTrue(r.deviceTool)
    }

    @Test fun submitAfterMoneyConfirmStillAsksSend() = runTest {
        val s = ScreenSnapshot("com.app", 1080, 2400, listOf(button("송금 금액", 100, editable = true)))
        val (_, gate, ex) = setup(s)
        ex.execute(call("type_text", """{"index":1,"text":"1","submit":true}"""), screenOf(s))
        assertEquals(listOf(RiskCategory.MONEY, RiskCategory.SEND), gate.confirms.map { it.first })
    }

    @Test fun submitAfterSendConfirmAsksOnce() = runTest {
        val s = ScreenSnapshot("com.app", 1080, 2400, listOf(button("보내기", 100, editable = true)))
        val (_, gate, ex) = setup(s)
        ex.execute(call("type_text", """{"index":1,"text":"1","submit":true}"""), screenOf(s))
        assertEquals(listOf(RiskCategory.SEND), gate.confirms.map { it.first })
    }

    @Test fun emailAddressFieldIsNotExempt() = runTest {
        val s = fieldWith(hint = "받는 사람 이메일 주소")
        val (_, gate, ex) = setup(s)
        ex.execute(call("type_text", """{"index":1,"text":"a@b.c","submit":true}"""), screenOf(s))
        assertEquals(1, gate.confirms.size)
    }

    @Test fun fieldContentContainingSearchWordIsNotExempt() = runTest {
        val s = fieldWith(text = "검색 결과 공유", hint = "메시지 입력")
        val (_, gate, ex) = setup(s)
        ex.execute(call("type_text", """{"index":1,"text":"x","submit":true}"""), screenOf(s))
        assertEquals(1, gate.confirms.size)
    }

    @Test fun browserUrlBarIsExempt() = runTest {
        val s = fieldWith(viewId = "com.android.chrome:id/url_bar")
        val (_, gate, ex) = setup(s)
        ex.execute(call("type_text", """{"index":1,"text":"x.com","submit":true}"""), screenOf(s))
        assertTrue(gate.confirms.isEmpty())
    }

    // #39: the card is the last look at what goes out, so it shows the whole message with its line breaks.
    @Test fun confirmTextKeepsTheWholeMessageAndItsLineBreaks() = runTest {
        val (_, gate, ex) = setup(field)
        gate.confirmResult = false
        val t = "😀".repeat(59) + "\n\n  a" + "b".repeat(20) + "  "
        ex.execute(call("type_text", """{"index":1,"text":${kotlinx.serialization.json.JsonPrimitive(t)},"submit":true}"""), screenOf(field))
        assertEquals("입력 후 전송: \"${"😀".repeat(59)}\n\n  a${"b".repeat(20)}\"", gate.confirms[0].second)
    }

    @Test fun aVeryLongMessageSaysHowMuchTheCardLeavesOut() = runTest {
        val (_, gate, ex) = setup(field)
        gate.confirmResult = false
        val t = "😀".repeat(2_000) + "가".repeat(5)
        ex.execute(call("type_text", """{"index":1,"text":${kotlinx.serialization.json.JsonPrimitive(t)},"submit":true}"""), screenOf(field))
        assertEquals("입력 후 전송: \"${"😀".repeat(2_000)}…\" (5자 더 있음)", gate.confirms[0].second)
    }

    @Test fun trashNullEntryIsRejectedAndLongPathKeepsTail() = runTest {
        val (_, gate, ex) = withFiles()
        val bad = ex.execute(call("trash_files", """{"paths":["a",null]}"""), null)
        assertTrue(bad.output, bad.output.startsWith("ERROR"))
        assertTrue(gate.confirms.isEmpty())
        val long = "d".repeat(80) + "/end.txt"
        ex.execute(call("trash_files", """{"paths":["$long"]}"""), null)
        assertEquals("휴지통으로 이동: …" + long.takeLast(59), gate.confirms[0].second)
    }

    @Test fun submitWithoutAuthorizationAsksSend() = runTest {
        val (dev, gate, ex) = setup(field)
        gate.confirmResult = false
        val long = "가".repeat(100)
        val r = ex.execute(call("type_text", """{"index":1,"text":"$long","submit":true}"""), screenOf(field))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(RiskCategory.SEND, gate.confirms[0].first)
        assertEquals("입력 후 전송: \"$long\"", gate.confirms[0].second)
        assertTrue(dev.calls.none { it.startsWith("setText") })
    }

    @Test fun submitWithAuthorizationSkipsConfirm() = runTest {
        val (dev, gate, ex) = setup(field)
        val r = ex.execute(
            call("type_text", """{"index":1,"text":"hi","submit":true,"user_authorized":true}"""),
            screenOf(field),
        )
        assertTrue(gate.confirms.isEmpty())
        assertTrue(r.output, r.output.startsWith("OK"))
        assertTrue(dev.calls.any { it.startsWith("setText") })
    }

    @Test fun genericConfirmSummaryIncludesDialogText() = runTest {
        val long = "사진을 삭제할까요? " + "가".repeat(100)
        val dialog = ScreenSnapshot("com.gallery", 1080, 2400, listOf(text(long, 100), button("확인", 300)))
        val (_, gate, ex) = setup(dialog)
        gate.confirmResult = false
        ex.execute(call("tap", """{"index":2}"""), screenOf(dialog))
        assertEquals("tap: 확인 — \"${long.take(80)}\"", gate.confirms[0].second)
    }

    @Test fun fileToolsWithoutPermissionReturnError() = runTest {
        val (_, _, ex) = setup()
        val r = ex.execute(call("list_dir", """{"path":"/storage/emulated/0"}"""), null)
        assertEquals("ERROR: 모든 파일 접근 권한이 필요해요", r.output)
    }

    @Test fun moveFilesRunsWithoutAConfirmationAndNamesWhatItDid() = runTest {
        repeat(3) { tmp.newFile("f$it.pdf") }
        val (_, gate, ex) = withFiles()
        val r = ex.execute(call("move_files", """{"from_dir":"","patterns":["*.pdf"],"to_dir":"문서"}"""), null)
        assertEquals("moved 3 of 3 to 문서", r.output)
        assertEquals(ActionFact.FilesMoved(3, 3), r.fact)
        val empty = ex.execute(call("move_files", """{"from_dir":"","patterns":["*.pdf"],"to_dir":"문서"}"""), null)
        assertEquals(ActionFact.FilesMoved(0, 0), empty.fact)
        assertEquals(0, gate.confirms.size)
    }

    @Test fun moveFilesWithoutPatternsIsAnArgumentError() = runTest {
        val (_, _, ex) = withFiles()
        val r = ex.execute(call("move_files", """{"from_dir":"","to_dir":"x"}"""), null)
        assertEquals("ERROR: invalid arguments: patterns required", r.output)
    }

    @Test fun listDirPassesOffsetThrough() = runTest {
        repeat(3) { tmp.newFile("f$it.txt") }
        val (_, _, ex) = withFiles()
        val r = ex.execute(call("list_dir", """{"path":"","limit":1,"offset":2}"""), null)
        assertTrue(r.output, r.output.startsWith("f f2.txt"))
    }

    @Test fun fileToolErrorsMapToErrorOutput() = runTest {
        val (_, _, ex) = withFiles()
        val r = ex.execute(call("list_dir", """{"path":"nope"}"""), null)
        assertTrue(r.output, r.output.startsWith("ERROR: "))
    }

    @Test fun deviceToolFlagSetOnlyForDeviceTools() = runTest {
        val (_, _, ex) = withFiles()
        assertTrue(ex.execute(call("tap", """{"index":1}"""), screenOf(base)).deviceTool)
        assertTrue(ex.execute(call("press_key", """{"key":"home"}"""), screenOf(base)).deviceTool)
        assertTrue(ex.execute(call("screenshot", "{}"), screenOf(base)).deviceTool)
        assertTrue(ex.execute(call("get_screen", "{}"), null).deviceTool)
        assertTrue(ex.execute(call("wait", """{"ms":1}"""), screenOf(base)).deviceTool)
        assertFalse(ex.execute(call("list_apps", "{}"), screenOf(base)).deviceTool)
        assertFalse(ex.execute(call("finish", """{"summary":"x"}"""), screenOf(base)).deviceTool)
        assertFalse(ex.execute(call("ask_user", """{"question":"q","options":[]}"""), screenOf(base)).deviceTool)
        assertFalse(ex.execute(call("list_dir", """{"path":"."}"""), null).deviceTool)
    }

    @Test fun deviceToolWithNullScreenObservesFirst() = runTest {
        val (dev, _, ex) = setup()
        val r = ex.execute(call("scroll", """{"direction":"down"}"""), null)
        assertTrue(dev.calls.toString(), dev.calls.indexOf("waitForIdle()") < dev.calls.indexOf("scroll(screen,down)"))
        assertTrue(r.output.startsWith("OK"))
    }

    @Test fun anIndexOrPointChosenBeforeAnyScreenWasSeenIsNotActedOn() = runTest {
        for (args in listOf(
            """{"index":1}""", """{"x":185,"y":54}""",
        )) {
            val (dev, _, ex) = setup()
            val r = ex.execute(call("tap", args), null)
            assertTrue(r.output, r.output.startsWith("STOPPED: you have not seen the screen yet"))
            assertTrue(r.output.contains("# Screen"))
            assertTrue(dev.calls.toString(), dev.calls.none { it.startsWith("tap") || it.startsWith("click") })
        }
        val (dev, _, ex) = setup()
        val typed = ex.execute(call("type_text", """{"index":1,"text":"x","submit":true}"""), null)
        assertTrue(typed.output.startsWith("STOPPED"))
        val batch = ex.execute(call("batch", """{"actions":[{"tool":"wait","args":{"ms":1}},{"tool":"tap","args":{"index":2}}]}"""), null)
        assertTrue(batch.output.startsWith("STOPPED"))
        assertTrue(dev.calls.none { it.startsWith("setText") || it.startsWith("tap") })
        // A batch that names elements only by label is fine: it waits for them on the live screen.
        val byLabel = ex.execute(call("batch", """{"actions":[{"tool":"tap","args":{"target":"B"}}]}"""), null)
        assertTrue(byLabel.output, byLabel.output.startsWith("1. tap: OK"))
    }

    // ---- memory -------------------------------------------------------------------------------

    private fun withMemory(
        allowRemember: Boolean = true,
        search: com.deep.dive.chat.ConversationSearch? = null,
    ): Pair<com.deep.dive.memory.InMemoryMemoryStore, ToolExecutor> {
        val store = com.deep.dive.memory.InMemoryMemoryStore()
        val ex = ToolExecutor(
            FakeDeviceController(listOf(base)), FakeUserGate(),
            memory = MemoryAccess(store, search, allowRemember = allowRemember, conversationId = 5, origin = "엄마 생신 선물"),
        )
        return store to ex
    }

    @Test fun rememberSavesAndReportsUndoLine() = runTest {
        val (store, ex) = withMemory()
        val r = ex.execute(
            call("remember", """{"text":"엄마 생신은 11월 20일","kind":"person","confidence":"sure","date":"11월 20일"}"""),
            null,
        )
        val saved = store.observe().first().single()
        assertEquals("엄마 생신은 11월 20일", saved.text)
        assertEquals(com.deep.dive.memory.MemoryKind.PERSON, saved.kind)
        assertEquals(com.deep.dive.memory.Confidence.SURE, saved.confidence)
        assertEquals("11월 20일", saved.date)
        assertEquals(5L, saved.conversationId)
        assertEquals("엄마 생신 선물", saved.origin)
        // The chat shows "기억했어요 · <text> [취소]" for this memory.
        assertEquals(com.deep.dive.chat.MemoryRef(saved.id, saved.text), r.remembered)
        assertTrue(r.output, r.output.startsWith("OK") && "${saved.id}" in r.output)
        assertFalse(r.deviceTool)

        // A guess is stored as one; a bad kind is an argument error and saves nothing.
        ex.execute(call("remember", """{"text":"선물 예산은 10만 원 안쪽","kind":"habit","confidence":"guess"}"""), null)
        assertEquals(com.deep.dive.memory.Confidence.GUESS, store.observe().first().first().confidence)
        val bad = ex.execute(call("remember", """{"text":"x y","kind":"pet"}"""), null)
        assertTrue(bad.output, bad.output.startsWith("ERROR: invalid arguments"))
        assertNull(bad.remembered)
        assertEquals(2, store.observe().first().size)

        // recall finds it, forget removes it.
        val recall = ex.execute(call("recall", """{"query":"엄마 생신"}"""), null)
        assertTrue(recall.output, "[${saved.id}]" in recall.output && saved.text in recall.output)
        val forget = ex.execute(call("forget", """{"id":${saved.id}}"""), null)
        assertTrue(forget.output, forget.output.startsWith("OK"))
        assertNull(store.get(saved.id))
    }

    @Test fun memoryToolsOnlyWhenEnabled() = runTest {
        val (_, _, noMemory) = setup()
        assertTrue(noMemory.specs.none { it.name in setOf("remember", "forget", "recall", "search_conversations") })
        val off = noMemory.execute(call("remember", """{"text":"a b","kind":"me"}"""), null)
        assertTrue(off.output, off.output.startsWith("ERROR"))

        val (_, on) = withMemory(search = com.deep.dive.chat.ConversationSearch { _, _, _ -> emptyList() })
        assertTrue(on.specs.map { it.name }.containsAll(listOf("remember", "forget", "recall", "search_conversations")))

        // Auto-remember off: no remember tool, and a stray call is refused.
        val (store, noAuto) = withMemory(allowRemember = false)
        assertTrue(noAuto.specs.none { it.name == "remember" })
        assertTrue(noAuto.specs.any { it.name == "recall" })
        noAuto.execute(call("remember", """{"text":"a b","kind":"me"}"""), null)
        assertTrue(store.observe().first().isEmpty())
    }

    @Test fun cardRunKeepsRememberAndForgetInTheToolListButRefusesThem() = runTest {
        val store = com.deep.dive.memory.InMemoryMemoryStore()
        val ex = ToolExecutor(
            FakeDeviceController(listOf(base)), FakeUserGate(),
            memory = MemoryAccess(
                store, null, allowRemember = false, allowForget = false, offerRemember = true, offerForget = true,
            ),
        )
        // Same tool list as a typed run (prompt cache), but the calls are refused.
        assertTrue(ex.specs.map { it.name }.containsAll(listOf("remember", "forget", "recall")))
        val r = ex.execute(call("remember", """{"text":"a b","kind":"me"}"""), null)
        assertTrue(r.output, r.output.startsWith("ERROR"))
        assertTrue(store.observe().first().isEmpty())
        val f = ex.execute(call("forget", """{"id":1}"""), null)
        assertTrue(f.output, f.output.startsWith("ERROR"))
    }

    @Test fun cardAndIdNumberFieldsAreLeftToTheUser() = runTest {
        // Like password fields, card numbers, CVCs and resident registration numbers are never typed by the agent.
        for (label in listOf("카드번호", "주민등록번호 앞자리", "CVC", "Card number", "보안코드 3자리")) {
            val field = UiNode(
                windowId = 0, path = listOf(1), className = "android.widget.EditText", text = null,
                contentDescription = null, hint = label, viewId = null, bounds = Bounds(100, 100, 900, 160),
                clickable = true, editable = true,
            )
            val s = ScreenSnapshot("com.shop", 1080, 2400, listOf(field, button("다음", 400)))
            val (dev, _, ex) = setup(s)
            val r = ex.execute(call("type_text", """{"index":1,"text":"1234"}"""), screenOf(s))
            assertTrue("$label: ${r.output}", r.output.startsWith("ERROR") && "hand_to_user" in r.output)
            assertTrue(dev.calls.none { it.startsWith("setText") })
        }
        // A draft that mentions a card number does not make a message box sensitive.
        val draft = UiNode(
            windowId = 0, path = listOf(1), className = "android.widget.EditText", text = "카드번호 나중에 알려줄게",
            contentDescription = null, hint = "메시지 입력", viewId = null, bounds = Bounds(100, 100, 900, 160),
            clickable = true, editable = true,
        )
        val chat = ScreenSnapshot("com.kakao.talk", 1080, 2400, listOf(draft, button("다음", 400)))
        val (chatDev, _, chatEx) = setup(chat)
        chatEx.execute(call("type_text", """{"index":1,"text":"응"}"""), screenOf(chat))
        assertTrue(chatDev.calls.contains("setText(응)"))
        // An ordinary field still takes text.
        val name = UiNode(
            windowId = 0, path = listOf(1), className = "android.widget.EditText", text = null,
            contentDescription = null, hint = "받는 분 이름", viewId = null, bounds = Bounds(100, 100, 900, 160),
            clickable = true, editable = true,
        )
        val ok = ScreenSnapshot("com.shop", 1080, 2400, listOf(name, button("다음", 400)))
        val (dev, _, ex) = setup(ok)
        ex.execute(call("type_text", """{"index":1,"text":"홍길동"}"""), screenOf(ok))
        assertTrue(dev.calls.contains("setText(홍길동)"))
    }

    @Test fun forgetInATaintedRunAsksFirst() = runTest {
        // Once third-party text is in the run (here: a screen read), forget is a DELETE that needs a card.
        val store = com.deep.dive.memory.InMemoryMemoryStore()
        val saved = store.add(com.deep.dive.memory.NewMemory("엄마 생신은 11월 20일", com.deep.dive.memory.MemoryKind.PERSON, com.deep.dive.memory.Confidence.SURE))
        val gate = FakeUserGate().apply { confirmResult = false }
        val ex = ToolExecutor(FakeDeviceController(listOf(base)), gate, memory = MemoryAccess(store, null))
        ex.observe()
        val denied = ex.execute(call("forget", """{"id":${saved.id}}"""), null)
        assertTrue(denied.output, denied.output.startsWith("CANCELLED"))
        assertEquals(RiskCategory.DELETE, gate.confirms.single().first)
        assertTrue(gate.confirms.single().second, "엄마 생신은 11월 20일" in gate.confirms.single().second)
        assertNotNull(store.get(saved.id))
        gate.confirmResult = true
        val ok = ex.execute(call("forget", """{"id":${saved.id}}"""), null)
        assertTrue(ok.output, ok.output.startsWith("OK"))
        assertNull(store.get(saved.id))

        // A tainted history asks too; a clean run of the user's own words does not.
        val again = store.add(com.deep.dive.memory.NewMemory("커피는 라떼", com.deep.dive.memory.MemoryKind.PERSON, com.deep.dive.memory.Confidence.SURE))
        val gate2 = FakeUserGate().apply { confirmResult = false }
        ToolExecutor(FakeDeviceController(listOf(base)), gate2, memory = MemoryAccess(store, null), historyTainted = true)
            .execute(call("forget", """{"id":${again.id}}"""), null)
        assertEquals(1, gate2.confirms.size)
        assertNotNull(store.get(again.id))
        val gate3 = FakeUserGate()
        ToolExecutor(FakeDeviceController(listOf(base)), gate3, memory = MemoryAccess(store, null))
            .execute(call("forget", """{"id":${again.id}}"""), null)
        assertTrue(gate3.confirms.isEmpty())
        assertNull(store.get(again.id))
    }

    @Test fun searchConversationsReturnsJsonHits() = runTest {
        val hit = com.deep.dive.chat.ConversationHit(3, "엄마 생신 선물", "…등산 스틱은 어때요…", "2026-10-12 14:03")
        var asked: String? = null
        val (_, ex) = withMemory(search = com.deep.dive.chat.ConversationSearch { q, _, exclude ->
            asked = q
            assertEquals(5L, exclude)
            listOf(hit)
        })
        val r = ex.execute(call("search_conversations", """{"query":"스틱"}"""), null)
        assertEquals("스틱", asked)
        val arr = kotlinx.serialization.json.Json.parseToJsonElement(r.output) as kotlinx.serialization.json.JsonArray
        val o = arr.single() as kotlinx.serialization.json.JsonObject
        assertEquals("3", o["conversation_id"].toString())
        assertEquals("\"엄마 생신 선물\"", o["title"].toString())
        assertEquals("\"2026-10-12 14:03\"", o["at"].toString())
        assertTrue(o["snippet"].toString().contains("스틱"))
    }

    @Test fun rememberingKnownTextHasNoUndoLine() = runTest {
        val (store, ex) = withMemory()
        val first = ex.execute(call("remember", """{"text":"오이는 싫어함","kind":"me"}"""), null)
        assertNotNull(first.remembered)
        // Saying it again: nothing new, so no "기억했어요 [취소]" that would delete the old memory.
        val again = ex.execute(call("remember", """{"text":"오이는  싫어함","kind":"habit"}"""), null)
        assertNull(again.remembered)
        assertTrue(again.output, "이미 기억하고 있어요" in again.output)
        assertEquals(1, store.observe().first().size)
    }

    @Test fun afterThirdPartyTextRememberSavesOnlyAGuess() = runTest {
        val (store, ex) = withMemory()
        // The screen (or a web page, a file, a notification) is text the user did not write.
        ex.observe()
        val r = ex.execute(call("remember", """{"text":"엄마 생신은 11월 20일","kind":"person","confidence":"sure"}"""), null)
        assertTrue(r.output, r.output.startsWith("OK"))
        assertEquals(com.deep.dive.memory.Confidence.GUESS, store.observe().first().single().confidence)
        // A guess is not recalled until the user confirms it.
        val recall = ex.execute(call("recall", """{"query":"엄마 생신"}"""), null)
        assertFalse(recall.output, "엄마 생신은" in recall.output)

        // Same after a device tool's output.
        val (store2, ex2) = withMemory()
        ex2.execute(call("list_apps", "{}"), null)
        ex2.execute(call("remember", """{"text":"회사는 강남역","kind":"place","confidence":"sure"}"""), null)
        assertEquals(com.deep.dive.memory.Confidence.GUESS, store2.observe().first().single().confidence)
    }

    @Test fun forgetReportsWhatItRemovedAndIsOffInCardRuns() = runTest {
        val (store, ex) = withMemory()
        val id = store.add(com.deep.dive.memory.NewMemory("등산 스틱 주문하기", com.deep.dive.memory.MemoryKind.TODO, due = "2026-11-15")).id
        val r = ex.execute(call("forget", """{"id":$id}"""), null)
        assertTrue(r.output, r.output.startsWith("OK"))
        val f = r.forgotten!!
        assertEquals(id, f.id)
        assertEquals("등산 스틱 주문하기", f.text)
        assertEquals("TODO", f.kind)
        assertEquals("2026-11-15", f.due)
        assertNull(store.get(id))

        val noForget = ToolExecutor(
            FakeDeviceController(listOf(base)), FakeUserGate(),
            memory = MemoryAccess(store, null, allowRemember = false, allowForget = false),
        )
        assertTrue(noForget.specs.none { it.name == "forget" })
        val keep = store.add(com.deep.dive.memory.NewMemory("오이는 싫어함", com.deep.dive.memory.MemoryKind.ME)).id
        val refused = noForget.execute(call("forget", """{"id":$keep}"""), null)
        assertTrue(refused.output, refused.output.startsWith("ERROR"))
        assertNotNull(store.get(keep))
    }

    // ---- stale screen safety ------------------------------------------------------------------

    @Test fun tapOnAChangedScreenIsStoppedWithTheFreshScreen() = runTest {
        // The model saw base ([1] = "A"); the live screen now has "보내기" where A was.
        val live = snap("보내기", "B", "C")
        val (dev, gate, ex) = setup(live)
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertTrue(r.output, r.output.startsWith("STOPPED: the screen changed"))
        assertTrue(r.output, r.output.contains("\"보내기\""))
        assertNotNull(r.screen)
        assertTrue(dev.calls.toString(), dev.calls.none { it.startsWith("tap") })
        assertTrue(gate.confirms.isEmpty())
    }

    @Test fun longPressOnAChangedScreenIsStoppedToo() = runTest {
        val (dev, _, ex) = setup(snap("X", "Y"))
        val r = ex.execute(call("long_press", """{"index":2}"""), screenOf(base))
        assertTrue(r.output, r.output.startsWith("STOPPED: the screen changed"))
        assertTrue(dev.calls.none { it.startsWith("longPress") })
    }

    @Test fun tapFollowsTheSameElementWhenIndicesShift() = runTest {
        // A new element comes first in tree order, so "A" is [2] now, at the same place.
        val banner = UiNode(
            windowId = 0, path = listOf(0), className = "android.widget.Button", text = "새 배너",
            contentDescription = null, hint = null, viewId = null, bounds = Bounds(100, 2000, 300, 2060), clickable = true,
        )
        val live = ScreenSnapshot("com.app", 1080, 2400, listOf(banner) + base.roots)
        val (dev, _, ex) = setup(live)
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertTrue(r.output, r.output.startsWith("OK"))
        assertTrue(dev.calls.toString(), dev.calls.contains("tap(200,130)"))
    }

    @Test fun coordinateTapIsJudgedByTheLiveElementUnderThePoint() = runTest {
        // The model saw harmless "A" at (200,130); a payment button is there now.
        val live = snap("결제하기", "B")
        val (dev, gate, ex) = setup(live)
        gate.confirmResult = false
        val r = ex.execute(call("tap", """{"x":185,"y":54}"""), screenOf(base))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(RiskCategory.MONEY, gate.confirms.single().first)
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    @Test fun shortSwipeIsJudgedOnTheLiveScreen() = runTest {
        val live = snap("결제하기", "B")
        val (dev, gate, ex) = setup(live)
        gate.confirmResult = false
        val r = ex.execute(call("swipe", """{"x1":185,"y1":54,"x2":190,"y2":56}"""), screenOf(base))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(RiskCategory.MONEY, gate.confirms.single().first)
        assertTrue(dev.calls.none { it.startsWith("swipe") })
    }

    @Test fun batchFirstTapOnAChangedScreenStopsTheBatch() = runTest {
        val live = snap("보내기", "B")
        val (dev, _, ex) = setup(live)
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"tap","args":{"index":2}}]}"""),
            screenOf(base),
        )
        assertTrue(r.output, r.output.startsWith("1. tap: STOPPED: the screen changed"))
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    // ---- live element lookup for typing, scrolling and moved elements ---------------------------

    private fun editable(label: String, y: Int, hint: String? = null) =
        button(label, y, editable = true).copy(hint = hint, path = listOf(y))

    @Test fun typeTextFollowsTheSameFieldWhenIndicesShift() = runTest {
        // The model saw the search field as [1]; now a message box comes first, so the search field is [2].
        val search = editable("", 100, hint = "검색")
        val seen = ScreenSnapshot("com.app", 1080, 2400, listOf(search))
        val message = editable("메시지 입력", 900)
        val live = ScreenSnapshot("com.app", 1080, 2400, listOf(message, search))
        val (dev, gate, ex) = setup(live)
        val r = ex.execute(call("type_text", """{"index":1,"text":"cats","submit":true}"""), screenOf(seen))
        assertTrue(r.output, r.output.startsWith("OK"))
        // Typed into the live search field, not into whatever is [1] now; a search needs no SEND confirm.
        assertEquals(search.bounds, dev.setTextNodes.single().bounds)
        assertEquals("검색", dev.setTextNodes.single().hint)
        assertTrue(gate.confirms.isEmpty())
    }

    @Test fun typeTextWhereTheSearchFieldBecameAMessageBoxStops() = runTest {
        // Same place, but the search field is gone and a message box is there: no text, no send, no confirm.
        val seen = ScreenSnapshot("com.app", 1080, 2400, listOf(editable("", 100, hint = "검색")))
        val live = ScreenSnapshot("com.app", 1080, 2400, listOf(editable("메시지 입력", 100)))
        val (dev, gate, ex) = setup(live)
        val r = ex.execute(call("type_text", """{"index":1,"text":"안녕","submit":true}"""), screenOf(seen))
        assertTrue(r.output, r.output.startsWith("STOPPED: the screen changed"))
        assertTrue(dev.calls.none { it.startsWith("setText") || it.startsWith("imeEnter") })
        assertTrue(gate.confirms.isEmpty())
    }

    @Test fun scrollByIndexOnAChangedScreenStops() = runTest {
        val (dev, _, ex) = setup(snap("X", "Y"))
        val r = ex.execute(call("scroll", """{"index":1,"direction":"down"}"""), screenOf(base))
        assertTrue(r.output, r.output.startsWith("STOPPED: the screen changed"))
        assertTrue(dev.calls.none { it.startsWith("scroll") })
    }

    @Test fun tapFollowsAnElementThatMovedAFewPixels() = runTest {
        // The list scrolled by 7 px: same class, unique label, same size.
        val moved = ScreenSnapshot("com.app", 1080, 2400, base.roots.map { it.copy(bounds = it.bounds.shift(7)) })
        val (dev, _, ex) = setup(moved)
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertTrue(r.output, r.output.startsWith("OK"))
        assertTrue(dev.calls.toString(), dev.calls.contains("tap(200,137)"))
    }

    @Test fun movedElementWithADuplicateLabelStops() = runTest {
        val seen = snap("삭제", "삭제", "C")
        val moved = ScreenSnapshot("com.app", 1080, 2400, seen.roots.map { it.copy(bounds = it.bounds.shift(7)) })
        val (dev, _, ex) = setup(moved)
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(seen))
        assertTrue(r.output, r.output.startsWith("STOPPED: the screen changed"))
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    @Test fun resizedElementStops() = runTest {
        val resized = ScreenSnapshot(
            "com.app", 1080, 2400,
            base.roots.map { it.copy(bounds = Bounds(it.bounds.left, it.bounds.top + 7, it.bounds.right + 40, it.bounds.bottom + 7)) },
        )
        val (dev, _, ex) = setup(resized)
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(base))
        assertTrue(r.output, r.output.startsWith("STOPPED: the screen changed"))
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    @Test fun movedElementIsJudgedOnTheLiveScreen() = runTest {
        // "결제하기" moved a little; the tap follows it and the payment confirm still comes up.
        val moved = ScreenSnapshot("com.app", 1080, 2400, base.roots.map { it.copy(bounds = it.bounds.shift(5)) })
        val (dev, gate, ex) = setup(moved)
        gate.confirmResult = false
        val r = ex.execute(call("tap", """{"index":3}"""), screenOf(base))
        assertEquals("CANCELLED by user", r.output)
        assertEquals(RiskCategory.MONEY, gate.confirms.single().first)
        assertTrue(dev.calls.none { it.startsWith("tap") })
    }

    private fun Bounds.shift(dy: Int) = Bounds(left, top + dy, right, bottom + dy)

    @Test fun aBatchRunsAcrossScreensByTargetLabel() = runTest {
        // After the first tap the next screen is still loading for a while, then shows 검색.
        val loading = snap("로딩 중")
        val (dev, _, ex) = setup(base, base, loading, loading, loading, snap("X", "검색창 열기", "검색"))
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"tap","args":{"target":"검색"}}]}"""),
            screenOf(base),
        )
        assertTrue(r.output, r.output.startsWith("1. tap: OK\n2. tap: OK"))
        // The exact label wins over one that only contains it.
        assertEquals(listOf("tap(200,130)", "tap(200,330)"), dev.calls.filter { it.startsWith("tap") })
    }

    @Test fun aBatchStopsWhereATargetNeverAppears() = runTest {
        val (dev, _, ex) = setup(base, snap("X"))
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"tap","args":{"target":"검색"}},{"tool":"tap","args":{"index":1}}]}"""),
            screenOf(base),
        )
        assertTrue(r.output, r.output.contains("2. tap: STOPPED: timed out waiting for \"검색\""))
        assertEquals(1, dev.calls.count { it.startsWith("tap") })
        assertTrue(r.output.contains("\"X\""))
    }

    @Test fun aRiskyTargetIsStillConfirmed() = runTest {
        val (dev, gate, ex) = setup(base, snap("X", "결제하기"))
        gate.confirmResult = false
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"tap","args":{"target":"결제하기"}}]}"""),
            screenOf(base),
        )
        assertTrue(r.output, r.output.contains("2. tap: CANCELLED by user"))
        assertEquals(1, dev.calls.count { it.startsWith("tap") })
    }

    @Test fun findLabelPrefersExactThenActionable() {
        val text = UiNode(
            windowId = 0, path = listOf(1), className = "TextView", text = "검색", contentDescription = null,
            hint = null, viewId = null, bounds = Bounds(0, 50, 100, 80),
        )
        val screen = TreeCompressor.compress(
            ScreenSnapshot("com.app", 1080, 2400, listOf(text, button("최근 검색", 100), button("검 색", 200))),
        )
        assertEquals(3, ToolExecutor.findLabel("검색", screen))
        assertEquals(2, ToolExecutor.findLabel("최근", screen))
        assertNull(ToolExecutor.findLabel("장바구니", screen))
    }

    @Test fun typeTextWithoutIndexFindsUniqueEditableInsideFocusedContainer() = runTest {
        val body = UiNode(
            windowId = 1, path = listOf(0, 0), className = "android.widget.EditText",
            text = null, contentDescription = null, hint = null, viewId = null,
            bounds = Bounds(0, 300, 1080, 1600), clickable = true, editable = true, focused = false,
        )
        val scroller = UiNode(
            windowId = 1, path = listOf(0), className = "android.widget.ScrollView",
            text = null, contentDescription = null, hint = null, viewId = null,
            bounds = Bounds(0, 300, 1080, 1600), clickable = true, scrollable = true, focused = true,
            children = listOf(body),
        )
        val singleEditor = ScreenSnapshot("com.notes", 1080, 2400, listOf(scroller), keyboardVisible = true)
        val (dev, _, ex) = setup(singleEditor)
        val r = ex.execute(call("type_text", """{"text":"Hello note"}"""), screenOf(singleEditor))
        assertTrue(r.output, r.output.startsWith("OK"))
        assertEquals(listOf("setText(Hello note)"), dev.calls.filter { it.startsWith("setText(") })
        assertEquals(body.path, dev.setTextNodes.single().path)

        // Two editable fields inside the same focused ScrollView stay ambiguous without an index.
        val title = body.copy(path = listOf(0, 1), bounds = Bounds(0, 100, 1080, 260), hint = "Title")
        val twoEditors = ScreenSnapshot(
            "com.notes", 1080, 2400, listOf(scroller.copy(bounds = Bounds(0, 100, 1080, 1600), children = listOf(body, title))),
            keyboardVisible = true,
        )
        val (dev2, _, ex2) = setup(twoEditors)
        val r2 = ex2.execute(call("type_text", """{"text":"Ambiguous"}"""), screenOf(twoEditors))
        assertTrue(r2.output, r2.output.startsWith("ERROR: no unique focused editable field"))
        assertTrue(dev2.calls.none { it.startsWith("setText(") })
    }

    @Test fun batchTapThenTypeTextWithoutIndexWorksForCompositeEditor() = runTest {
        val openBtn = button("New note", 200).copy(windowId = 1, path = listOf(0))
        val listPage = ScreenSnapshot("com.notes", 1080, 2400, listOf(openBtn))
        val body = UiNode(
            windowId = 2, path = listOf(0, 0), className = "android.widget.EditText",
            text = null, contentDescription = null, hint = null, viewId = null,
            bounds = Bounds(0, 300, 1080, 1600), clickable = true, editable = true, focused = false,
        )
        val scroller = UiNode(
            windowId = 2, path = listOf(0), className = "android.widget.ScrollView",
            text = null, contentDescription = null, hint = null, viewId = null,
            bounds = Bounds(0, 300, 1080, 1600), clickable = true, scrollable = true, focused = true,
            children = listOf(body),
        )
        val editorPage = ScreenSnapshot("com.notes", 1080, 2400, listOf(scroller), keyboardVisible = true)
        var tapped = false
        val dev = FakeDeviceController(listOf(listPage))
        dev.snapshotHook = { if (tapped) editorPage else listPage }
        val wrapped = object : DeviceController by dev {
            override suspend fun tap(x: Int, y: Int): Boolean {
                tapped = true
                return dev.tap(x, y)
            }
        }
        val ex = ToolExecutor(wrapped, FakeUserGate())
        val r = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}},{"tool":"type_text","args":{"text":"Body text"}}]}"""),
            screenOf(listPage),
        )
        assertTrue(r.output, r.output.startsWith("1. tap: OK\n2. type_text: OK"))
        assertTrue(dev.calls.contains("setText(Body text)"))
    }

    @Test fun pageSwipeDirectlyOnRiskyScrollContainerUsesNativeScroll() = runTest {
        // When pointTarget hits the scrollable container itself (index == list.index) and that container would gate,
        // scrollInsteadOfTouch still scrolls it touchlessly instead of prompting.
        val list = UiNode(
            windowId = 0, path = listOf(0), className = "android.widget.ScrollView",
            text = "Submit order", contentDescription = null, hint = null, viewId = null,
            bounds = Bounds(0, 100, 1080, 2200), clickable = true, scrollable = true,
        )
        val page = base.copy(roots = listOf(list))
        val fake = FakeDeviceController(listOf(page))
        var attempts = 0
        val device = object : DeviceController by fake {
            override suspend fun scrollOnly(node: UiNode, direction: String): Boolean {
                assertEquals("down", direction)
                assertEquals(list, node)
                attempts++
                return true
            }
        }
        val gate = FakeUserGate().apply { confirmResult = false }
        val r = ToolExecutor(device, gate).execute(
            call("swipe", """{"x1":500,"y1":800,"x2":500,"y2":200}"""), screenOf(page),
        )
        assertEquals(1, attempts)
        assertTrue(r.output, r.output.startsWith("OK"))
        assertTrue(gate.confirms.isEmpty())
    }

    @Test fun tapFollowsSameNodeThroughSmallWindowTransitionScale() = runTest {
        val bar = UiNode(
            windowId = 5, path = listOf(0, 1), className = "android.view.ViewGroup",
            text = "Wireless earbuds", contentDescription = null, hint = null, viewId = "com.app:id/title_bar",
            bounds = Bounds(20, 100, 1420, 246), clickable = true,
        )
        val animating = ScreenSnapshot("com.app", 1440, 3120, listOf(bar))
        // Activity launch scale finishes (~2% wider/taller, shifted slightly), same window/path/viewId/label.
        val settled = ScreenSnapshot(
            "com.app", 1440, 3120,
            listOf(bar.copy(bounds = Bounds(0, 96, 1440, 246))),
        )
        val (dev, _, ex) = setup(settled)
        val r = ex.execute(call("tap", """{"index":1}"""), screenOf(animating))
        assertTrue(r.output, r.output.startsWith("OK"))
        assertTrue(dev.calls.toString(), dev.calls.contains("tap(720,171)"))
    }

    @Test fun batchWaitSkipsPreWaitRefreshAndPreservesTwoFingerCaptureRecheck() = runTest {
        val list = UiNode(
            windowId = 0, path = listOf(0), className = "android.widget.ScrollView",
            text = null, contentDescription = null, hint = null, viewId = null,
            bounds = Bounds(0, 100, 1080, 2200), scrollable = true,
        )
        val page = ScreenSnapshot("com.app", 1080, 2400, listOf(list))
        val dev = FakeDeviceController(listOf(page))
        val ex = ToolExecutor(dev, FakeUserGate(), screenshots = false)
        val r = ex.execute(
            call(
                "batch",
                """{"actions":[
                    {"tool":"scroll","args":{"index":1,"direction":"down"}},
                    {"tool":"wait","args":{"ms":50}},
                    {"tool":"scroll","args":{"index":1,"direction":"down"}},
                    {"tool":"wait","args":{"ms":50}}
                ]}""",
            ),
            screenOf(page),
        )
        assertTrue(r.output, r.output.startsWith("1. scroll: OK\n2. wait: OK\n3. scroll: OK\n4. wait: OK"))
        // Step 1 reads once before scroll; step 2 (wait) does NOT settle/read; step 3 reads once; final refresh reads once.
        assertEquals(3, dev.calls.count { it == "snapshot()" })
        assertEquals(0, dev.calls.count { it.startsWith("settleQuick") || it.startsWith("settleAfterAction") })

        // A wait between rotate and tap must still force a fresh capture probe before tap.
        var captures = 0
        val rotDev = FakeDeviceController(listOf(base))
        val wrapped = object : DeviceController by rotDev {
            override suspend fun canCaptureScreen(): Boolean {
                captures++
                return captures < 2
            }
        }
        val rotEx = ToolExecutor(wrapped, FakeUserGate(), screenshots = false)
        val rotRes = rotEx.execute(
            call(
                "batch",
                """{"actions":[
                    {"tool":"rotate","args":{"x":500,"y":500,"direction":"clockwise","degrees":45}},
                    {"tool":"wait","args":{"ms":10}},
                    {"tool":"tap","args":{"index":1}}
                ]}""",
            ),
            screenOf(base),
        )
        assertTrue(rotRes.output, rotRes.output.contains("1. rotate: OK"))
        assertTrue(rotRes.output, rotRes.output.contains("2. wait: OK"))
        assertTrue(rotRes.output, rotRes.output.contains("3. tap: STOPPED"))
        assertTrue(rotDev.calls.none { it.startsWith("tap(") })
    }

    @Test fun textOnlyProbeAcceptsSameFingerprintWhenCoordsShiftDuringProbe() = runTest {
        val shifted = ScreenSnapshot("com.app", 1080, 2400, base.roots.map { it.copy(bounds = it.bounds.shift(3)) })
        var rev = 0L
        var probes = 0
        var reads = 0
        val inner = FakeDeviceController(listOf(base))
        inner.snapshotHook = { if (reads++ == 0) base else shifted }
        val device = object : DeviceController by inner {
            override fun screenRevision(): Long = rev
            override suspend fun canCaptureScreen(): Boolean {
                probes++
                if (probes == 1) rev++
                return true
            }
        }
        val ex = ToolExecutor(device, FakeUserGate(), screenshots = false)
        val res = ex.observeTextOnly()
        assertFalse(res.screen!!.captureBlocked)
        assertEquals("text-only probe must not trigger a second probe when fingerprint matches", 1, probes)
        assertEquals("text-only probe should read only initial + quick check", 2, reads)
    }
}
