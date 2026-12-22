package com.deep.dive.log

/** Where a touch landed, in display pixels of a [width] x [height] screen; the log draws it on the last screenshot. */
class LogTouch(val x: Int, val y: Int, val x2: Int?, val y2: Int?, val width: Int, val height: Int)

/** One entry of the verbose log. The first line of [text] is its headline; the rest is folded away in the page. */
class LogEntry(
    /** 'V', 'D', 'I', 'W' or 'E', as in logcat. */
    val level: Char,
    val tag: String,
    val text: String,
    val error: Throwable? = null,
    /** A screenshot (JPEG) to keep next to the entry. */
    val jpeg: ByteArray? = null,
    val touch: LogTouch? = null,
    /** Starts a new part of the log (a run, a call): listed in the page's menu. */
    val section: Boolean = false,
    /** Already written to logcat by the caller. */
    val inLogcat: Boolean = false,
    val at: Long = System.currentTimeMillis(),
    val thread: String = Thread.currentThread().name,
)

fun interface LogSink {
    fun add(entry: LogEntry)
}

/**
 * The verbose log: what the app does, step by step, with the screenshots it took (Settings > Logs). Nothing is kept
 * unless a [LogSink] is installed ([LogSetup] does, when the setting is on), so the agent's plain JVM code can log
 * without Android and unit tests log nowhere. The message lambdas only run while the log is on.
 *
 * Everything is masked by [LogRedact] before it is stored. Still never pass a token, a key or a password.
 */
object AppLog {
    @Volatile private var sink: LogSink? = null

    val on: Boolean get() = sink != null

    fun install(next: LogSink?) {
        sink = next
    }

    fun v(tag: String, text: () -> String) = write('V', tag, null, text)
    fun d(tag: String, text: () -> String) = write('D', tag, null, text)
    fun i(tag: String, text: () -> String) = write('I', tag, null, text)
    fun w(tag: String, error: Throwable? = null, text: () -> String) = write('W', tag, error, text)
    fun e(tag: String, error: Throwable? = null, text: () -> String) = write('E', tag, error, text)

    /** A new part of the log, such as a run. */
    fun section(tag: String, text: () -> String) {
        sink?.add(LogEntry('I', tag, safely(text), section = true))
    }

    fun shot(tag: String, jpeg: ByteArray, text: () -> String) {
        sink?.add(LogEntry('D', tag, safely(text), jpeg = jpeg))
    }

    fun touch(tag: String, touch: LogTouch, text: () -> String) {
        sink?.add(LogEntry('D', tag, safely(text), touch = touch))
    }

    /** For [Log], whose callers have already built the message and sent it to logcat. */
    internal fun fromLogcat(level: Char, tag: String, text: String, error: Throwable?) {
        sink?.add(LogEntry(level, tag, text, error, inLogcat = true))
    }

    private fun write(level: Char, tag: String, error: Throwable?, text: () -> String) {
        sink?.add(LogEntry(level, tag, safely(text), error))
    }

    /** A message that cannot be built must not break what it describes. */
    private fun safely(text: () -> String): String = try {
        text()
    } catch (e: Exception) {
        "(this log message failed: $e)"
    }
}

/** Milliseconds since [startNs] (System.nanoTime). */
fun msSince(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000
