package com.deep.dive.log

import java.io.File
import java.io.FileNotFoundException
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
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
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
    private class QueuedEntry(val entry: LogEntry, val bytes: Long)

    private val queue = LinkedBlockingQueue<Any>(MAX_QUEUED)
    private val queuedBytes = AtomicLong(0L)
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
        if (closed) return
        // Bound string and queued heap memory BEFORE enqueueing so a slow disk can never cause Heap OOM.
        val trimmedText = if (entry.text.length > MAX_TEXT) {
            entry.text.take(MAX_TEXT) + "\n[cut: ${entry.text.length} characters in all]"
        } else {
            entry.text
        }
        val textBytes = trimmedText.length.toLong() * 2L
        val jpegBytes = entry.jpeg?.size?.toLong() ?: 0L
        val dropJpeg = jpegBytes > 0L && queuedBytes.get() + textBytes + jpegBytes > MAX_QUEUED_BYTES
        val bounded = if (trimmedText !== entry.text || dropJpeg) {
            LogEntry(
                level = entry.level,
                tag = entry.tag,
                text = trimmedText,
                error = entry.error,
                jpeg = if (dropJpeg) null else entry.jpeg,
                touch = entry.touch,
                section = entry.section,
                inLogcat = entry.inLogcat,
                at = entry.at,
                thread = entry.thread,
            )
        } else {
            entry
        }
        val itemBytes = textBytes + (bounded.jpeg?.size?.toLong() ?: 0L)
        if (queuedBytes.get() + itemBytes > MAX_QUEUED_BYTES && bounded.jpeg == null && queuedBytes.get() > MAX_QUEUED_BYTES) {
            dropped.incrementAndGet()
            return
        }
        val item = QueuedEntry(bounded, itemBytes)
        if (queue.offer(item)) {
            queuedBytes.addAndGet(itemBytes)
        } else {
            dropped.incrementAndGet()
        }
    }

    /** Waits until everything logged so far is on disk; false when that takes longer than [timeoutMs]. */
    fun flush(timeoutMs: Long = 2_000): Boolean = !closed && wait(timeoutMs, Wait(CountDownLatch(1)))

    /** Deletes every session, then goes on in a new one. */
    fun clear(timeoutMs: Long = 10_000): Boolean = !closed && wait(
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
        try {
            var dirty = false
            var lastFlushNs = System.nanoTime()
            while (true) {
                val item = queue.poll() ?: run {
                    if (dirty) {
                        val elapsedMs = (System.nanoTime() - lastFlushNs) / 1_000_000L
                        val remainingMs = FLUSH_INTERVAL_MS - elapsedMs
                        if (remainingMs <= 0L) {
                            guarded { session?.flush() }
                            dirty = false
                            lastFlushNs = System.nanoTime()
                            queue.take()
                        } else {
                            queue.poll(remainingMs, TimeUnit.MILLISECONDS) ?: run {
                                guarded { session?.flush() }
                                dirty = false
                                lastFlushNs = System.nanoTime()
                                queue.take()
                            }
                        }
                    } else {
                        queue.take()
                    }
                }
                when (item) {
                    is QueuedEntry -> {
                        queuedBytes.addAndGet(-item.bytes)
                        guarded { write(item.entry) }
                        dirty = true
                        if ((System.nanoTime() - lastFlushNs) / 1_000_000L >= FLUSH_INTERVAL_MS) {
                            guarded { session?.flush() }
                            dirty = false
                            lastFlushNs = System.nanoTime()
                        }
                    }
                    is Wait -> {
                        guarded {
                            item.run()
                            session?.flush()
                            if (item.close) session?.close()
                        }
                        dirty = false
                        lastFlushNs = System.nanoTime()
                        item.latch.countDown()
                        if (item.close) return
                    }
                }
            }
        } catch (t: Throwable) {
            // Even an Error (e.g. OOM) must release pending flush/close waiters instead of hanging them forever.
            closed = true
            try { mirror('E', "log", "log writer stopped: $t") } catch (_: Throwable) {}
        } finally {
            closed = true
            try { session?.close() } catch (_: Throwable) {}
            session = null
            while (true) {
                val pending = queue.poll() ?: break
                if (pending is Wait) pending.latch.countDown()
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
        // add() already bounded entry.text to MAX_TEXT.
        val text = LogRedact.clean(entry.text)
        val trace = entry.error?.let { LogRedact.clean(it.stackTraceToString().take(MAX_TEXT)) }
        if (!entry.inLogcat) {
            val head = text.substring(0, LogPage.firstLineEnd(text))
            val suffix = trace?.let { " | " + it.substring(0, LogPage.firstLineEnd(it)) } ?: ""
            mirror(entry.level, entry.tag, head + suffix)
        }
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
        private val txt = CountingWriter(File(dir, TEXT).bufferedWriter())
        private val html: CountingWriter
        private val time = TIME.withZone(zone)
        private var textSize = 0L
        private var size = 0L
        private var shots = 0
        private var lastShot: String? = null
        private var lastShotSize = -1
        private var lastShotCrc = 0L
        private var shotsSinceSpaceCheck = 0
        private var bytesSinceSpaceCheck = 0L
        private var lastUsableSpace = Long.MAX_VALUE

        val full: Boolean get() = textSize >= textLimit || size >= sessionLimit

        init {
            html = try {
                CountingWriter(File(dir, PAGE).bufferedWriter()).also {
                    it.write(LogPage.head(dir.name, UUID.randomUUID().toString()))
                }
            } catch (t: Throwable) {
                try { txt.close() } catch (_: Throwable) {}
                throw t
            }
        }

        fun write(entry: LogEntry, text: String, trace: String?) {
            val at = time.format(Instant.ofEpochMilli(entry.at))
            val shot = entry.jpeg?.let(::saveShot)
            val txtBefore = txt.bytes
            txt.write(at)
            txt.write(' '.code)
            txt.write(entry.level.code)
            txt.write(' '.code)
            txt.write(entry.tag)
            txt.write(": ")
            writeIndented(txt, text, LogPage.trimmedEnd(text))
            if (trace != null) {
                txt.write("\n    ")
                writeIndented(txt, trace, LogPage.trimmedEnd(trace))
            }
            if (shot != null) {
                txt.write("\n    [screenshot: ")
                txt.write(shot)
                txt.write(']'.code)
            }
            txt.write('\n'.code)

            // The page shows a touch on the newest screenshot, the one it was aimed at.
            val htmlBefore = html.bytes
            LogPage.writeRow(html, at, entry, text, trace, shot ?: entry.touch?.let { lastShot })
            val rowBytes = html.bytes - htmlBefore
            textSize += rowBytes
            size += (txt.bytes - txtBefore) + rowBytes
        }

        private fun writeIndented(out: Writer, s: String, end: Int) {
            var start = 0
            while (start < end) {
                val nl = s.indexOf('\n', start)
                if (nl < 0 || nl >= end) {
                    out.write(s, start, end - start)
                    break
                }
                if (nl > start) out.write(s, start, nl - start)
                out.write("\n    ")
                start = nl + 1
            }
        }

        private fun saveShot(jpeg: ByteArray): String? {
            // The same picture twice in a row (a read that changed nothing) is kept once, without pinning raw JPEGs.
            val crc = CRC32().apply { update(jpeg) }.value
            if (jpeg.size == lastShotSize && crc == lastShotCrc && lastShot != null) return lastShot
            if (shotsSinceSpaceCheck == 0 || shotsSinceSpaceCheck >= SPACE_CHECK_SHOTS || bytesSinceSpaceCheck >= SPACE_CHECK_BYTES) {
                lastUsableSpace = root.usableSpace
                shotsSinceSpaceCheck = 0
                bytesSinceSpaceCheck = 0L
            }
            if (lastUsableSpace < MIN_FREE) return null
            val path = SHOTS + "/" + (++shots).toString().padStart(4, '0') + ".jpg"
            File(dir, path).writeBytes(jpeg)
            size += jpeg.size
            shotsSinceSpaceCheck++
            bytesSinceSpaceCheck += jpeg.size
            lastUsableSpace -= jpeg.size
            lastShotSize = jpeg.size
            lastShotCrc = crc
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

    /** Wraps a [Writer] and tracks exact UTF-8 byte counts as characters stream through, avoiding rescans. */
    private class CountingWriter(private val out: Writer) : Writer() {
        var bytes = 0L
            private set
        private var pendingHighSurrogate = false

        override fun write(c: Int) {
            out.write(c)
            bytes += countChar(c)
        }

        override fun write(cbuf: CharArray, off: Int, len: Int) {
            out.write(cbuf, off, len)
            var n = 0L
            for (i in off until off + len) n += countChar(cbuf[i].code)
            bytes += n
        }

        override fun write(str: String, off: Int, len: Int) {
            out.write(str, off, len)
            var n = 0L
            for (i in off until off + len) n += countChar(str[i].code)
            bytes += n
        }

        private fun countChar(code: Int): Long {
            if (pendingHighSurrogate) {
                pendingHighSurrogate = false
                if (code in 0xDC00..0xDFFF) return 1L // 3 (high) + 1 (low) = 4 UTF-8 bytes for the pair.
            }
            return when {
                code < 0x80 -> 1L
                code < 0x800 -> 2L
                code in 0xD800..0xDBFF -> {
                    pendingHighSurrogate = true
                    3L
                }
                else -> 3L
            }
        }

        override fun flush() = out.flush()
        override fun close() = out.close()
    }

    companion object {
        const val TEXT = "log.txt"
        const val PAGE = "log.html"
        const val SHOTS = "shots"
        private const val MAX_QUEUED = 20_000
        private const val MAX_QUEUED_BYTES = 8L shl 20
        private const val MAX_TEXT = 400_000
        private const val MIN_FREE = 200L shl 20
        private const val RETRY_MS = 10_000L
        private const val FLUSH_INTERVAL_MS = 500L
        private const val SPACE_CHECK_SHOTS = 10
        private const val SPACE_CHECK_BYTES = 5L shl 20

        // Locale.ROOT: ASCII digits whatever the phone's language, so names sort and can be searched.
        private val NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.ROOT)
        private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)
        private val SESSION = Regex("""\d{4}-\d\d-\d\d_\d\d-\d\d-\d\d(-\d+)?""")

        /** The session folders under [root], newest first. */
        fun sessions(root: File): List<File> =
            root.listFiles { f -> f.isDirectory && SESSION.matches(f.name) }.orEmpty().sortedByDescending { it.name }

        /** [session] as one zip file: the page, the text and the screenshots, under the session's name. */
        fun zip(session: File, to: OutputStream) = ZipOutputStream(to.buffered()).use { out ->
            val files = session.walkTopDown().filter { it.isFile }.toList()
            for (f in files) {
                if (!f.isFile) continue
                val entryName = "${session.name}/${f.relativeTo(session).invariantSeparatorsPath}"
                try {
                    if (f.name.endsWith(".jpg", ignoreCase = true) || f.name.endsWith(".jpeg", ignoreCase = true)) {
                        // JPEGs are already compressed: store without wasting CPU on DEFLATE.
                        val bytes = f.readBytes()
                        val crc = CRC32().apply { update(bytes) }.value
                        val entry = ZipEntry(entryName).apply {
                            method = ZipEntry.STORED
                            size = bytes.size.toLong()
                            compressedSize = bytes.size.toLong()
                            this.crc = crc
                        }
                        out.putNextEntry(entry)
                        out.write(bytes)
                        out.closeEntry()
                    } else {
                        out.putNextEntry(ZipEntry(entryName))
                        f.inputStream().use { it.copyTo(out) }
                        out.closeEntry()
                    }
                } catch (_: FileNotFoundException) {
                    // File pruned concurrently during zip.
                }
            }
        }

        fun sizeOf(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}
