package com.deep.dive.files

import android.content.Context
import com.deep.dive.chat.Attachment
import com.deep.dive.chat.AttachmentFiles
import com.deep.dive.log.Log
import com.deep.dive.model.InputItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Base64

/** The photos of older conversations, kept in files/attachments until their conversation is deleted. */
class AttachmentStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, AttachmentFiles.DIR)

    /** The stored image as model input; null when its file is gone. */
    fun loadImage(attachment: Attachment): InputItem.UserImage? {
        val file = AttachmentFiles.resolve(attachment, dir) ?: return null
        return try {
            InputItem.UserImage(Base64.getEncoder().encodeToString(file.readBytes()), "image/jpeg")
        } catch (e: Exception) {
            null
        }
    }

    /** Startup cleanup: attachment images older than a day that no message refers to ([referenced] file names). */
    suspend fun sweep(referenced: Set<String>) = withContext(Dispatchers.IO) {
        val removed = AttachmentFiles.sweep(dir, referenced, System.currentTimeMillis())
        if (removed > 0) Log.i("AttachmentStore", "swept $removed unreferenced attachment files")
    }
}
