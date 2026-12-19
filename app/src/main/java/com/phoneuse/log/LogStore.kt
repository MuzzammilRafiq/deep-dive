package com.phoneuse.log

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.Writer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * The verbose log on disk: one folder per session (a start of the app, or a full folder) under [root], holding
 *  - log.txt, for searching: "12:03:44.123 D tool: tap ..." with the rest of a long entry indented under it;
 *  - log.html, the same entries with their screenshots, filters and the touches drawn in (see [LogPage]);
 *  - shots/, the screenshots.
 *
 * Both files are only ever appended to, so they can be read at any moment, after a crash too. All the work, masking
 * included, happens on one background thread; a caller only queues its entry. The oldest sessions go once all of them
 * take more than [totalLimit]. Plain JVM code.
 */
class LogStore(
    private val root: File,
    /** What every session starts with: the app, the phone. */
    private val about: String = "",
    /** Gets each masked entry that is not in logcat yet. */
    private val mirror: (level: Char, tag: String, line: String) -> Unit = { _, _, _ -> },
    private val sessionLimit: Long = 60L shl 20,
    private val textLimit: Long = 8L shl 20,
    private val totalLimit: Long = 400L shl 20,
    private val zone: ZoneId = ZoneId.systemDefault(),
) : LogSink {
    private class Wait(val latch: CountDownLatch, val close: Boolean = false, val run: () -> Unit = {})

    private val queue = LinkedBlockingQueue<Any>(MAX_QUEUED)
    private val dropped = AtomicInteger(0)
    private var session: Session? = null

    /** Entries the disk refused since the last one it took, and when it is tried again. */
    private var failed = 0
    private var retryAt = 0L

    @Volatile private var closed = false

    init {
        thread(name = "vd-log", isDaemon = true) { work() }
    }

    override fun add(entry: LogEntry) {
        // Never blocks the caller: with a full queue (the disk cannot keep up) the entry is lost, and counted.
        if (!closed && !queue.offer(entry)) dropped.incrementAndGet()
    }

    /** Waits until everything logged so far is on disk; false when that takes longer than [timeoutMs]. */
    fun flush(timeoutMs: Long = 2_000): Boolean = wait(timeoutMs, Wait(CountDownLatch(1)))

    /** Deletes every session, then goes on in a new one. */
    fun clear(timeoutMs: Long = 10_000): Boolean = wait(
        timeoutMs,
        Wait(CountDownLatch(1)) {
            session?.close()
            session = null
            sessions(root).forEach { it.deleteRecursively() }
        },
    )

    fun close() {
        closed = true
        wait(2_000, Wait(CountDownLatch(1), close = true))
    }

    private fun wait(timeoutMs: Long, item: Wait): Boolean = try {
        queue.offer(item, timeoutMs, TimeUnit.MILLISECONDS) && item.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun work() {
        while (true) {
            val item = queue.poll() ?: run {
                guarded { session?.flush() }
                queue.take()
            }
            when (item) {
                is LogEntry -> guarded { write(item) }
                is Wait -> {
                    guarded {
                        item.run()
                        session?.flush()
                        if (item.close) session?.close()
                    }
                    item.latch.countDown()
                    if (item.close) return
                }
            }
        }
    }

    /** A full or missing disk must not end the log for good: the session is opened again for the next entry. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            if (failed++ == 0) mirror('W', "log", "writing the log failed: $e")
            retryAt = System.currentTimeMillis() + RETRY_MS
            val broken = session
            session = null
            try {
                broken?.close()
            } catch (_: IOException) {
                // The same disk again.
            }
        }
    }

    private fun write(entry: LogEntry) {
        if (failed > 0 && System.currentTimeMillis() < retryAt) {
            failed++
            return
        }
        val open = session?.takeUnless { it.full } ?: startSession(entry.at)
        val lost = dropped.getAndSet(0) + failed
        failed = 0
        if (lost > 0) "$lost entries were lost here: the disk could not take them".let { open.write(LogEntry('W', "log", it), it, null) }
        val text = LogRedact.clean(if (entry.text.length > MAX_TEXT) entry.text.take(MAX_TEXT) + "\n[cut: ${entry.text.length} characters in all]" else entry.text)
        val trace = entry.error?.let { LogRedact.clean(it.stackTraceToString().take(MAX_TEXT)) }
        if (!entry.inLogcat) mirror(entry.level, entry.tag, text.lineSequence().first() + (entry.error?.let { " | $it" }?.let(LogRedact::clean) ?: ""))
        open.write(entry, text, trace)
    }

    private fun startSession(start: Long): Session {
        val before = session
        before?.close()
        session = null
        prune()
        val name = NAME.withZone(zone).format(Instant.ofEpochMilli(start))
        val dir = generateSequence(0) { it + 1 }.map { File(root, if (it == 0) name else "$name-$it") }.first { !it.exists() }
        if (!File(dir, SHOTS).mkdirs()) throw IOException("cannot create $dir")
        val next = Session(dir)
        session = next
        val intro = "Session ${dir.name}" + (before?.let { " (continues ${it.dir.name})" } ?: "") + "\n" + about
        next.write(LogEntry('I', "log", intro, at = start), LogRedact.clean(intro), null)
        return next
    }

    private fun prune() {
        val old = sessions(root)
        val sizes = old.associateWith(::sizeOf)
        var total = sizes.values.sum()
        // Oldest first; names sort by time.
        for (dir in old.sortedBy { it.name }) {
            if (total <= totalLimit) break
            total -= sizes.getValue(dir)
            dir.deleteRecursively()
        }
    }

    private inner class Session(val dir: File) {
        private val txt: Writer = File(dir, TEXT).bufferedWriter()
        private val html: Writer = File(dir, PAGE).bufferedWriter()
        private val time = TIME.withZone(zone)
        private var textSize = 0L
        private var size = 0L
        private var shots = 0
        private var lastShot: String? = null
        private var lastJpeg: ByteArray? = null

        val full: Boolean get() = textSize >= textLimit || size >= sessionLimit

        init {
            html.write(LogPage.head(dir.name, UUID.randomUUID().toString()))
        }

        fun write(entry: LogEntry, text: String, trace: String?) {
            val at = time.format(Instant.ofEpochMilli(entry.at))
            val shot = entry.jpeg?.let(::saveShot)
            val line = buildString {
                append(at).append(' ').append(entry.level).append(' ').append(entry.tag).append(": ")
                append(text.trimEnd().replace("\n", "\n    "))
                trace?.let { append("\n    ").append(it.trimEnd().replace("\n", "\n    ")) }
                shot?.let { append("\n    [screenshot: ").append(it).append(']') }
                append('\n')
            }
            // The page shows a touch on the newest screenshot, the one it was aimed at.
            val row = LogPage.row(at, entry, text, trace, shot ?: entry.touch?.let { lastShot })
            txt.write(line)
            html.write(row)
            textSize += row.length
            size += line.length + row.length
        }

        private fun saveShot(jpeg: ByteArray): String? {
            // The same picture twice in a row (a read that changed nothing) is kept once.
            if (lastJpeg?.contentEquals(jpeg) == true) return lastShot
            if (root.usableSpace < MIN_FREE) return null
            val path = SHOTS + "/" + (++shots).toString().padStart(4, '0') + ".jpg"
            File(dir, path).writeBytes(jpeg)
            size += jpeg.size
            lastJpeg = jpeg
            lastShot = path
            return path
        }

        fun flush() {
            txt.flush()
            html.flush()
        }

        fun close() {
            txt.use { html.close() }
        }
    }

    companion object {
        const val TEXT = "log.txt"
        const val PAGE = "log.html"
        const val SHOTS = "shots"
        private const val MAX_QUEUED = 20_000
        private const val MAX_TEXT = 400_000
        private const val MIN_FREE = 200L shl 20
        private const val RETRY_MS = 10_000L

        // Locale.ROOT: ASCII digits whatever the phone's language, so names sort and can be searched.
        private val NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.ROOT)
        private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)
        private val SESSION = Regex("""\d{4}-\d\d-\d\d_\d\d-\d\d-\d\d(-\d+)?""")

        /** The session folders under [root], newest first. */
        fun sessions(root: File): List<File> =
            root.listFiles { f -> f.isDirectory && SESSION.matches(f.name) }.orEmpty().sortedByDescending { it.name }

        /** [session] as one zip file: the page, the text and the screenshots, under the session's name. */
        fun zip(session: File, to: OutputStream) = ZipOutputStream(to.buffered()).use { out ->
            for (f in session.walkTopDown().filter { it.isFile }) {
                out.putNextEntry(ZipEntry("${session.name}/${f.relativeTo(session).invariantSeparatorsPath}"))
                f.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }

        fun sizeOf(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}
