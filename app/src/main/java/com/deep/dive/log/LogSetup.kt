package com.deep.dive.log

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.KeyguardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.MediaStore
import android.util.Log as AndroidLog
import androidx.core.content.FileProvider
import androidx.core.content.edit
import com.deep.dive.BuildConfig.APP_NAME
import com.deep.dive.BuildConfig
import com.deep.dive.service.PhoneUseAccessibilityService
import java.io.File
import java.io.IOException

/**
 * Turns the verbose log ([AppLog]) on and off with Settings > Logs, and adds what only Android knows: crashes, why the
 * process ended last time, activities coming and going. On by default in debug builds only: the log keeps screenshots
 * and what was on screen. It stays in the app's own folder until the user shares it.
 */
object LogSetup {
    private const val PREFS = "local_controls"
    private const val ENABLED = "verbose_log"
    private const val EXIT_SEEN = "verbose_log_exit_seen"
    private const val FLUSH_ON_CRASH_MS = 3_000L
    private const val LOGCAT_LINE = 3_500
    private const val ZIP = "application/zip"

    private val lock = Any()
    @Volatile private var store: LogStore? = null
    private var hooked = false

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(ENABLED, BuildConfig.DEBUG)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit { putBoolean(ENABLED, on) }
        val app = context.applicationContext as Application
        if (on) open(app, "the log was turned on in Settings") else close()
    }

    /** First thing in the process: registers hooks in memory, then resolves prefs and disk off the main thread. */
    fun start(app: Application) {
        synchronized(lock) { hook(app) }
        kotlin.concurrent.thread(name = "vd-log-init", isDaemon = true) {
            if (enabled(app)) openOnWorker(app, "the app's process started")
        }
    }

    /** Where the sessions are. The app's external folder: `adb pull` reaches it, other apps do not. */
    fun root(context: Context): File = File(context.getExternalFilesDir(null) ?: context.filesDir, "logs")

    private fun open(app: Application, why: String) {
        if (openSync(app)) {
            // Collect phoneState (7+ system Binder IPCs) and past exit reasons off the caller thread.
            kotlin.concurrent.thread(name = "vd-log-init", isDaemon = true) {
                logStartDetails(app, why)
            }
        }
    }

    private fun openOnWorker(app: Application, why: String) {
        if (openSync(app)) logStartDetails(app, why)
    }

    private fun openSync(app: Application): Boolean {
        val logRoot = root(app)
        val info = about(app)
        return synchronized(lock) {
            if (store != null || !enabled(app)) return false
            val next = LogStore(logRoot, info, mirror = { level, tag, line ->
                AndroidLog.println(PRIORITIES.getValue(level), "VD.$tag", line.take(LOGCAT_LINE))
            })
            store = next
            AppLog.install(next)
            hook(app)
            true
        }
    }

    private fun logStartDetails(app: Application, why: String) {
        AppLog.section("app") { "$why (pid ${Process.myPid()})\n${phoneState(app)}" }
        logPastExits(app)
    }

    private fun close() {
        val closing = synchronized(lock) {
            val current = store ?: return
            AppLog.i("app") { "the log was turned off in Settings" }
            AppLog.install(null)
            store = null
            current
        }
        closing.close()
    }

    /** Puts everything logged so far on disk, before the files are read. */
    fun flush() {
        store?.flush()
    }

    /** Deletes every log and shared copy; logging goes on in a new session if it is on. */
    fun clear(context: Context) {
        val open = store
        if (open != null) open.clear() else LogStore.sessions(root(context)).forEach { it.deleteRecursively() }
        shared(context).deleteRecursively()
    }

    // ---- saving and sharing -------------------------------------------------------------------------

    private fun shared(context: Context) = File(context.cacheDir, "logs")

    private fun zipName(session: File) = "$APP_NAME-log-${session.name}.zip"

    /**
     * Saves [session] as a zip in the phone's Downloads, to keep or inspect later: it stays there when the app's own
     * copy is deleted. Returns the file's name. Not on the main thread.
     */
    fun save(context: Context, session: File): String {
        flush()
        val name = zipName(session)
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, ZIP)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Downloads unavailable")
        try {
            LogStore.zip(session, resolver.openOutputStream(uri) ?: throw IOException("Downloads unavailable"))
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        AppLog.i("app") { "saved $name to Downloads" }
        return name
    }

    /** A zip of [session] and the intent that sends it. Writes a file: not on the main thread. */
    fun share(context: Context, session: File): Intent {
        flush()
        val dir = shared(context)
        dir.deleteRecursively()
        dir.mkdirs()
        val zip = File(dir, zipName(session))
        LogStore.zip(session, zip.outputStream())
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.attachments", zip)
        val send = Intent(Intent.ACTION_SEND).setType(ZIP).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri(zip.name, uri)
        return Intent.createChooser(send, zip.name)
    }

    // ---- what only Android knows --------------------------------------------------------------------

    /** Once per process; these look at [AppLog] each time, so they cost nothing while the log is off. */
    private fun hook(app: Application) {
        if (hooked) return
        hooked = true
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            AppLog.e("crash", e) { "the app crashed on thread ${thread.name}" }
            // Read @Volatile store without taking lock so a crash while lock is held can never deadlock.
            store?.flush(FLUSH_ON_CRASH_MS)
            before?.uncaughtException(thread, e)
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private fun log(a: Activity, what: String) = AppLog.d("activity") { "${a.javaClass.simpleName} $what" }
            override fun onActivityCreated(a: Activity, state: Bundle?) =
                log(a, "created" + (if (state != null) " again (restored)" else "") + ", intent ${describe(a.intent)}")
            override fun onActivityStarted(a: Activity) = log(a, "started")
            override fun onActivityResumed(a: Activity) = log(a, "resumed (in front)")
            override fun onActivityPaused(a: Activity) = log(a, "paused")
            override fun onActivityStopped(a: Activity) = log(a, "stopped (not visible)")
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = log(a, "destroyed" + if (a.isFinishing) " (finished)" else "")
        })
    }

    /** An intent without its extras' values: they carry signatures and the user's text. */
    fun describe(intent: Intent?): String {
        if (intent == null) return "none"
        val extras = try {
            intent.extras?.keySet()?.joinToString()
        } catch (_: RuntimeException) {
            "unreadable"
        }
        return listOfNotNull(
            intent.action, intent.component?.flattenToShortString(), intent.dataString?.let { "data=$it" },
            extras?.let { "extras=[$it]" }, "flags=0x${Integer.toHexString(intent.flags)}",
        ).joinToString(" ")
    }

    /** Why the process ended before: a crash, an ANR (with its stacks), the system short of memory, the user. */
    private fun logPastExits(app: Application) {
        try {
            val prefs = prefs(app)
            val seen = prefs.getLong(EXIT_SEEN, 0L)
            val exits = app.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 10)
                .filter { it.timestamp > seen }
            for (x in exits.sortedBy { it.timestamp }) {
                val bad = x.reason in BAD_EXITS
                val text = buildString {
                    append("an earlier process ended: ").append(EXITS[x.reason] ?: "reason ${x.reason}")
                    append("\nat ").append(java.time.Instant.ofEpochMilli(x.timestamp)).append(", pid ").append(x.pid)
                    append(", status ").append(x.status).append(", importance ").append(x.importance)
                    append("\nmemory: pss ").append(x.pss).append(" kB, rss ").append(x.rss).append(" kB")
                    x.description?.let { append("\n").append(it) }
                    if (x.reason == ApplicationExitInfo.REASON_ANR) {
                        x.traceInputStream?.bufferedReader()?.use { append("\n\n").append(it.readText()) }
                    }
                }
                if (bad) AppLog.w("app") { text } else AppLog.i("app") { text }
            }
            exits.maxOfOrNull { it.timestamp }?.let { prefs.edit { putLong(EXIT_SEEN, it) } }
        } catch (e: Exception) {
            AppLog.w("app", e) { "reading why the app ended last time failed" }
        }
    }

    private fun about(app: Application): String {
        val m = app.resources.displayMetrics
        return """
            app: ${app.packageName} ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE})
            phone: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), patch ${Build.VERSION.SECURITY_PATCH}
            build: ${Build.DISPLAY}
            screen: ${m.widthPixels}x${m.heightPixels}, density ${m.density}, font scale ${app.resources.configuration.fontScale}
            languages: ${app.resources.configuration.locales.toLanguageTags()}, time zone ${java.util.TimeZone.getDefault().id}
        """.trimIndent()
    }

    /** What around the app can explain a failure: memory, network, power, lock and the accessibility connection. */
    fun phoneState(context: Context): String = try {
        val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val power = context.getSystemService(PowerManager::class.java)
        val battery = context.getSystemService(BatteryManager::class.java)
        val service = PhoneUseAccessibilityService.instance
        val heap = Runtime.getRuntime()
        """
            accessibility service: ${if (service == null) "off" else if (service.isConnectionLive()) "on" else "held, but its connection is gone"}
            network: ${network(context)}
            battery: ${battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%${if (battery.isCharging) ", charging" else ""}, battery saver ${if (power.isPowerSaveMode) "on" else "off"}, ${if (power.isIgnoringBatteryOptimizations(context.packageName)) "not battery-optimized" else "battery-optimized"}
            screen: ${if (power.isInteractive) "on" else "off"}, ${if (context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) "locked" else "unlocked"}
            memory: ${memory.availMem shr 20} of ${memory.totalMem shr 20} MB free${if (memory.lowMemory) " (LOW)" else ""}, app heap ${(heap.totalMemory() - heap.freeMemory()) shr 20} of ${heap.maxMemory() shr 20} MB
        """.trimIndent()
    } catch (e: Exception) {
        "phone state unreadable: $e"
    }

    private fun network(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val c = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "none"
        val kind = listOf(
            NetworkCapabilities.TRANSPORT_WIFI to "Wi-Fi", NetworkCapabilities.TRANSPORT_CELLULAR to "mobile data",
            NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet", NetworkCapabilities.TRANSPORT_VPN to "VPN",
        ).filter { c.hasTransport(it.first) }.joinToString("+") { it.second }.ifEmpty { "other" }
        return kind + if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "" else " (no internet)"
    }

    private val PRIORITIES = mapOf(
        'V' to AndroidLog.VERBOSE, 'D' to AndroidLog.DEBUG, 'I' to AndroidLog.INFO, 'W' to AndroidLog.WARN, 'E' to AndroidLog.ERROR,
    )
    private val EXITS = mapOf(
        ApplicationExitInfo.REASON_ANR to "it stopped responding (ANR)",
        ApplicationExitInfo.REASON_CRASH to "it crashed",
        ApplicationExitInfo.REASON_CRASH_NATIVE to "it crashed in native code",
        ApplicationExitInfo.REASON_DEPENDENCY_DIED to "something it depended on died",
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to "it used too many resources",
        ApplicationExitInfo.REASON_EXIT_SELF to "it exited by itself",
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE to "it could not start",
        ApplicationExitInfo.REASON_LOW_MEMORY to "the system was short of memory",
        ApplicationExitInfo.REASON_OTHER to "the system ended it",
        ApplicationExitInfo.REASON_PERMISSION_CHANGE to "a permission changed",
        ApplicationExitInfo.REASON_SIGNALED to "it was killed by a signal",
        ApplicationExitInfo.REASON_USER_REQUESTED to "the user stopped it",
        ApplicationExitInfo.REASON_FREEZER to "the system could not keep it frozen",
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE to "its package was changed (disabled or similar)",
        ApplicationExitInfo.REASON_PACKAGE_UPDATED to "the app was updated",
        ApplicationExitInfo.REASON_USER_STOPPED to "its user profile was stopped",
    )
    private val BAD_EXITS = setOf(
        ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
        ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED,
    )
}
