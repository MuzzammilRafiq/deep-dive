package com.deep.dive.log

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

class LogStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun text(session: File) = File(session, LogStore.TEXT).readText()
    private fun page(session: File) = File(session, LogStore.PAGE).readText()
    private fun only() = LogStore.sessions(tmp.root).single()

    @Test fun keepsEntriesInOrderWithTheirDetailsAndStackTraces() {
        val store = LogStore(tmp.root, about = "app: test 1.0")
        store.add(LogEntry('I', "run", "first line\nsecond line"))
        store.add(LogEntry('E', "tool", "it broke", error = IllegalStateException("boom")))
        assertTrue(store.flush())

        val log = text(only())
        assertTrue(log, log.contains(Regex("""^\d\d:\d\d:\d\d\.\d{3} I log: Session \S+\n    app: test 1\.0\n""")))
        assertTrue(log, log.contains(" I run: first line\n    second line\n"))
        assertTrue(log, log.contains(" E tool: it broke\n    java.lang.IllegalStateException: boom\n"))
        assertTrue(log, log.contains("LogStoreTest.keepsEntries"))
        assertTrue(log.indexOf("first line") < log.indexOf("it broke"))
        assertTrue(page(only()).contains("it broke"))
    }

    @Test fun keepsScreenshotsAndDrawsTheNextTouchOnTheNewestOne() {
        val store = LogStore(tmp.root)
        val one = byteArrayOf(1, 2, 3)
        val sameLenDifferent = byteArrayOf(1, 2, 9)
        store.add(LogEntry('D', "phone", "shot", jpeg = one))
        store.add(LogEntry('D', "phone", "the same shot", jpeg = one.copyOf()))
        store.add(LogEntry('D', "phone", "same length different bytes", jpeg = sameLenDifferent))
        store.add(LogEntry('D', "phone", "another", jpeg = byteArrayOf(4)))
        store.add(LogEntry('D', "phone", "swipe", touch = LogTouch(10, 20, 30, 40, 1080, 2400)))
        assertTrue(store.flush())

        val shots = File(only(), LogStore.SHOTS)
        assertEquals(listOf("0001.jpg", "0002.jpg", "0003.jpg"), shots.list()!!.sorted())
        assertArrayEquals(one, File(shots, "0001.jpg").readBytes())
        assertArrayEquals(sameLenDifferent, File(shots, "0002.jpg").readBytes())
        assertTrue(text(only()).contains("the same shot\n    [screenshot: shots/0001.jpg]"))
        val swipe = page(only()).lines().single { "<span>swipe</span>" in it }
        assertTrue(swipe, swipe.contains("src=\"shots/0003.jpg\"") && swipe.contains("M10 20L30 40") && swipe.contains("viewBox=\"0 0 1080 2400\""))
    }

    @Test fun nothingLoggedCanBecomeMarkupOrAScriptInThePage() {
        val store = LogStore(tmp.root)
        val nasty = "</pre><script>alert('x')</script>\" onload=\"y"
        store.add(LogEntry('I', nasty, "$nasty\n$nasty", error = Exception(nasty)))
        assertTrue(store.flush())
        val html = page(only())
        assertEquals("only the page's own script", 1, Regex("<script").findAll(html).count())
        assertFalse(html.contains("alert('x')"))
        assertTrue(html.contains("&lt;script&gt;alert(&#39;x&#39;)"))
    }

    @Test fun masksSecretsInTheTextTheTraceThePageAndLogcat() {
        val mirrored = ArrayList<String>()
        val store = LogStore(tmp.root, mirror = { _, _, line -> mirrored += line })
        LogRedact.hide("my-very-own-secret-value")
        store.add(LogEntry('W', "http", "key is my-very-own-secret-value", error = Exception("my-very-own-secret-value")))
        assertTrue(store.flush())
        for (out in listOf(text(only()), page(only()), mirrored.joinToString())) {
            assertTrue(out, out.contains("key is ***"))
            assertFalse(out, out.contains("my-very-own"))
        }
    }

    @Test fun whatIsInLogcatAlreadyIsNotSentThereAgain() {
        val mirrored = ArrayList<String>()
        val store = LogStore(tmp.root, mirror = { _, _, line -> mirrored += line })
        store.add(LogEntry('W', "a", "from logcat", inLogcat = true))
        store.add(LogEntry('W', "a", "ours\nwith details"))
        assertTrue(store.flush())
        assertEquals(listOf("ours"), mirrored)
    }

    @Test fun aFullSessionGoesOnInANewFolderAndTheOldestGoFirst() {
        val store = LogStore(tmp.root, sessionLimit = 4_000, totalLimit = 40_000)
        repeat(60) { store.add(LogEntry('D', "phone", "shot $it", jpeg = ByteArray(3_900) { _ -> it.toByte() })) }
        store.add(LogEntry('I', "run", "the last one"))
        assertTrue(store.flush())
        val sessions = LogStore.sessions(tmp.root)
        assertTrue("${sessions.size}", sessions.size > 1)
        assertTrue("${sessions.sumOf(LogStore::sizeOf)}", sessions.sumOf(LogStore::sizeOf) < 60_000)
        assertEquals(1, sessions.count { "the last one" in text(it) })
        assertTrue(sessions.any { "(continues " in text(it) })
        assertFalse(sessions.any { "shot 0\n" in text(it) })
    }

    @Test fun aSessionSavedAsAZipHoldsThePageTheTextAndThePictures() {
        val store = LogStore(tmp.root)
        store.add(LogEntry('D', "phone", "a picture", jpeg = byteArrayOf(7, 8)))
        assertTrue(store.flush())
        val bytes = ByteArrayOutputStream().also { LogStore.zip(only(), it) }.toByteArray()
        val files = HashMap<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip -> generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes() } }
        val name = only().name
        assertEquals(setOf("$name/log.txt", "$name/log.html", "$name/shots/0001.jpg"), files.keys)
        assertArrayEquals(byteArrayOf(7, 8), files["$name/shots/0001.jpg"])
        assertEquals(text(only()), files.getValue("$name/log.txt").decodeToString())
    }

    @Test fun clearDeletesEverythingAndLoggingGoesOn() {
        val store = LogStore(tmp.root)
        store.add(LogEntry('I', "run", "before"))
        assertTrue(store.clear())
        assertEquals(emptyList<File>(), LogStore.sessions(tmp.root))
        store.add(LogEntry('I', "run", "after"))
        assertTrue(store.flush())
        assertTrue("after" in text(only()) && "before" !in text(only()))
    }

    @Test fun aDiskThatRefusesNeverReachesTheCaller() {
        val file = tmp.newFile("not-a-folder")
        val problems = ArrayList<String>()
        val store = LogStore(file, mirror = { _, _, line -> problems += line })
        repeat(5) { store.add(LogEntry('I', "run", "lost")) }
        assertTrue(store.flush())
        assertEquals(1, problems.count { it.startsWith("writing the log failed") })
    }

    @Test fun nothingIsBuiltWhileTheLogIsOff() {
        AppLog.install(null)
        AppLog.i("run") { throw AssertionError("built") }
        val seen = ArrayList<LogEntry>()
        AppLog.install(seen::add)
        try {
            AppLog.w("run") { throw IllegalStateException("cannot say") }
            AppLog.section("run") { "a run" }
        } finally {
            AppLog.install(null)
        }
        assertTrue(seen[0].text.contains("cannot say"))
        assertTrue(seen[1].section)
    }
}
