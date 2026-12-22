package com.deep.dive.app

import com.deep.dive.i18n.tr
import android.app.NotificationManager
import android.content.Context
import com.deep.dive.chat.ChatDb
import com.deep.dive.chat.ChatDbSchema
import com.deep.dive.chat.SqliteChatRepository
import com.deep.dive.log.LogRedact
import com.deep.dive.log.LogSetup
import com.deep.dive.phone.NotificationStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Settings "모든 데이터 지우기", all of it in one place and off the main thread: conversations, the
 * notification history, usage counts, memories and app tips, the "나에 대해" text, this app's notifications in the shade, the camera
 * cache, and finally the database file is compacted so deleted text leaves the disk. Sign-ins stay. Each part fails on its own, so one broken store never keeps the rest; the result names
 * the parts that failed.
 */
object FullWipe {
    private val LOG: java.util.logging.Logger = java.util.logging.Logger.getLogger("FullWipe")

    /** Runs every part; returns the names of those that failed. */
    suspend fun run(context: Context): List<String> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        runParts(
            listOf(
                tr("Chats", "대화") to {
                    val chats = AppGraph.chats
                    val ids = chats.conversations().first().map { it.id }
                    if (chats is SqliteChatRepository) chats.deleteAll(ids) else ids.forEach { chats.delete(it) }
                },
                tr("Notification history", "알림 기록") to { NotificationStore.get(app).clear() },
                tr("Usage", "사용량") to { AppGraph.usage.clear() },
                tr("Memories", "기억") to {
                    AppGraph.memories.deleteAll()
                    AppGraph.memories.deleteAllTips()
                },
                tr("About me", "나에 대해") to {
                    val p = AppGraph.settings.personalization.first()
                    if (p.about.isNotEmpty()) AppGraph.settings.setPersonalization(p.copy(about = ""))
                },
                tr("Notifications", "알림") to { app.getSystemService(NotificationManager::class.java)?.cancelAll() },
                tr("Logs", "로그") to {
                    LogSetup.clear(app)
                    LogRedact.clear()
                },
                // Last, after every delete: deleted text leaves the full-text segments and the free pages.
                tr("Storage cleanup", "저장 공간 정리") to {
                    val db = ChatDb.get(app).writable
                    ChatDbSchema.compact.forEach(db::execSQL)
                },
            ),
        )
    }

    /** Runs each part in order whatever the others do; the names of the parts that threw. */
    suspend fun runParts(parts: List<Pair<String, suspend () -> Unit>>): List<String> =
        parts.mapNotNull { (name, block) ->
            try {
                block()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warning("wiping $name failed: ${e.javaClass.simpleName}")
                name
            }
        }

    /** What the toast says after [run]. */
    fun resultText(failed: List<String>): String =
        if (failed.isEmpty()) tr("Erased all chats and memories", "모든 대화와 기억을 지웠어요")
        else tr("Couldn't erase some items: ${failed.joinToString(", ")}", "일부를 지우지 못했어요: ${failed.joinToString(", ")}")
}
