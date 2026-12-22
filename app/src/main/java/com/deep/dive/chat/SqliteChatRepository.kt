package com.deep.dive.chat

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File

/**
 * [ChatRepository] on SQLite (`chat.db`). Each write bumps [version], which makes every open flow re-query.
 * Deleting a conversation also deletes its attachment images from [attachmentsDir].
 */
class SqliteChatRepository(private val helper: ChatDb, private val attachmentsDir: File? = null) : ChatRepository {
    constructor(context: Context) : this(ChatDb.get(context), File(context.filesDir, AttachmentFiles.DIR))

    private val version = MutableStateFlow(0L)

    override fun conversations(): Flow<List<Conversation>> = version.map {
        helper.readableDatabase.query(
            "conversations", arrayOf("id", "title", "updated_at"), null, null, null, null, "updated_at DESC, id DESC",
        ).use { c ->
            buildList { while (c.moveToNext()) add(Conversation(c.getLong(0), c.getString(1), c.getLong(2))) }
        }
    }.flowOn(Dispatchers.IO)

    override fun messages(conversationId: Long): Flow<List<ChatMessage>> = version.map {
        helper.readableDatabase.query(
            "messages",
            arrayOf("id", "conversation_id", "role", "text", "steps_json", "created_at", "cards_json", "attachments_json"),
            "conversation_id = ?", arrayOf(conversationId.toString()), null, null, "id ASC",
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val role = runCatching { MessageRole.valueOf(c.getString(2)) }.getOrNull() ?: continue
                    val extras = CardsColumn.decode(c.getString(6))
                    add(
                        ChatMessage(
                            id = c.getLong(0),
                            conversationId = c.getLong(1),
                            role = role,
                            text = c.getString(3),
                            steps = StepsCodec.decode(c.getString(4)),
                            createdAt = c.getLong(5),
                            extras = extras,
                            attachments = AttachmentsColumn.decode(c.getString(7)),
                        ),
                    )
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun createConversation(title: String): Long = write { db ->
        db.insertOrThrow("conversations", null, ContentValues().apply {
            put("title", title)
            put("updated_at", System.currentTimeMillis())
        })
    }

    override suspend fun addMessage(
        conversationId: Long,
        role: MessageRole,
        text: String,
        steps: List<StepLog>,
        extras: ReplyExtras,
        attachments: List<Attachment>,
        thirdParty: Boolean,
    ): Long =
        write { db ->
            // A message for a deleted (or unknown) conversation is dropped rather than left orphaned.
            val exists = db.rawQuery("SELECT 1 FROM conversations WHERE id = ?", arrayOf(conversationId.toString()))
                .use { it.moveToFirst() }
            if (!exists) return@write ChatRepository.NO_MESSAGE
            // The flag first, in the same transaction: third-party text is never stored in a clean conversation.
            if (thirdParty) {
                db.update("conversations", ContentValues().apply { put("third_party_seen", 1) }, "id = ?", arrayOf(conversationId.toString()))
            }
            val now = System.currentTimeMillis()
            val id = db.insertOrThrow("messages", null, ContentValues().apply {
                put("conversation_id", conversationId)
                put("role", role.name)
                put("text", text)
                put("steps_json", StepsCodec.encode(steps))
                put("created_at", now)
                CardsColumn.encode(extras)?.let { put("cards_json", it) }
                AttachmentsColumn.encode(attachments)?.let { put("attachments_json", it) }
            })
            touch(db, conversationId, now)
            id
        }

    /** Reads every conversation with its messages in two SQL queries (skipping unused cards_json decode). */
    suspend fun allForExport(): List<Pair<Conversation, List<ChatMessage>>> = withContext(Dispatchers.IO) {
        val db = helper.readableDatabase
        val convs = db.query(
            "conversations", arrayOf("id", "title", "updated_at"), null, null, null, null, "updated_at DESC, id DESC",
        ).use { c ->
            buildList { while (c.moveToNext()) add(Conversation(c.getLong(0), c.getString(1), c.getLong(2))) }
        }
        if (convs.isEmpty()) return@withContext emptyList()
        val byConv = HashMap<Long, MutableList<ChatMessage>>(convs.size)
        db.query(
            "messages",
            arrayOf("id", "conversation_id", "role", "text", "steps_json", "created_at", "attachments_json"),
            null, null, null, null, "conversation_id ASC, id ASC",
        ).use { c ->
            while (c.moveToNext()) {
                val role = runCatching { MessageRole.valueOf(c.getString(2)) }.getOrNull() ?: continue
                val cid = c.getLong(1)
                byConv.getOrPut(cid) { ArrayList() }.add(
                    ChatMessage(
                        id = c.getLong(0),
                        conversationId = cid,
                        role = role,
                        text = c.getString(3),
                        steps = StepsCodec.decode(c.getString(4)),
                        createdAt = c.getLong(5),
                        attachments = AttachmentsColumn.decode(c.getString(6)),
                    ),
                )
            }
        }
        convs.map { it to (byConv[it.id] ?: emptyList()) }
    }

    /** File names of every stored attachment image, for the startup sweep of unreferenced files. */
    suspend fun attachmentFiles(): Set<String> = withContext(Dispatchers.IO) {
        helper.readableDatabase.rawQuery("SELECT attachments_json FROM messages WHERE attachments_json IS NOT NULL", null).use { c ->
            buildSet {
                while (c.moveToNext()) {
                    for (a in AttachmentsColumn.decode(c.getString(0))) a.file?.let { add(File(it).name) }
                }
            }
        }
    }

    override suspend fun rename(conversationId: Long, title: String) {
        write { db ->
            db.update("conversations", ContentValues().apply { put("title", title) }, "id = ?", arrayOf(conversationId.toString()))
        }
    }

    /** Conversation ids whose latest message is an unanswered USER turn older than [startedAt]. */
    suspend fun findInterrupted(startedAt: Long): List<Long> = withContext(Dispatchers.IO) {
        helper.readableDatabase.rawQuery(
            "SELECT m.conversation_id FROM messages m " +
                "INNER JOIN (SELECT conversation_id, MAX(id) AS max_id FROM messages GROUP BY conversation_id) last " +
                "ON m.id = last.max_id " +
                "WHERE m.role = ? AND m.created_at < ?",
            arrayOf(MessageRole.USER.name, startedAt.toString()),
        ).use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0)) }
        }
    }

    /** Removes [conversationIds] together with all their messages and attachment files in one transaction. */
    suspend fun deleteAll(conversationIds: Collection<Long>) {
        val ids = conversationIds.distinct()
        if (ids.isEmpty()) return
        val files = write { db ->
            val attached = ArrayList<Attachment>()
            for (chunk in ids.chunked(500)) {
                val placeholders = List(chunk.size) { "?" }.joinToString(",")
                val args = chunk.map { it.toString() }.toTypedArray()
                db.rawQuery(
                    "SELECT attachments_json FROM messages WHERE conversation_id IN ($placeholders) AND attachments_json IS NOT NULL",
                    args,
                ).use { c -> while (c.moveToNext()) attached += AttachmentsColumn.decode(c.getString(0)) }
                db.delete("messages", "conversation_id IN ($placeholders)", args)
                db.delete("conversations", "id IN ($placeholders)", args)
            }
            attached
        }
        attachmentsDir?.let { dir -> withContext(Dispatchers.IO) { AttachmentFiles.delete(files, dir) } }
    }

    override suspend fun delete(conversationId: Long) {
        deleteAll(listOf(conversationId))
    }

    override suspend fun thirdPartySeen(conversationId: Long): Boolean = withContext(Dispatchers.IO) {
        helper.readableDatabase.rawQuery(
            "SELECT third_party_seen FROM conversations WHERE id = ?",
            arrayOf(conversationId.toString()),
        ).use { c -> c.moveToFirst() && c.getInt(0) != 0 }
    }

    override suspend fun markThirdPartySeen(conversationId: Long) {
        write { db ->
            db.update("conversations", ContentValues().apply { put("third_party_seen", 1) }, "id = ?", arrayOf(conversationId.toString()))
        }
    }

    private suspend fun <T> write(block: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) {
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        val result = try {
            block(db).also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
        version.update { it + 1 }
        result
    }

    private fun touch(db: SQLiteDatabase, conversationId: Long, at: Long) {
        db.update("conversations", ContentValues().apply { put("updated_at", at) }, "id = ?", arrayOf(conversationId.toString()))
    }
}
