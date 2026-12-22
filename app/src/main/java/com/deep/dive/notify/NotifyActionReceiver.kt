package com.deep.dive.notify

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import com.deep.dive.BuildConfig.APP_NAME
import com.deep.dive.log.AppLog
import com.deep.dive.log.Log
import android.widget.Toast
import com.deep.dive.app.AppGraph
import com.deep.dive.chat.MessageRole
import com.deep.dive.i18n.tr
import com.deep.dive.ui.LaunchToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The buttons of deep-dive's notifications ([Notifier]). Not exported, and every intent must carry a valid
 * [LaunchToken] for its action and key as well, so only our own PendingIntents act.
 */
class NotifyActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        AppLog.i("touch") { "notification button: $action" }
        val token = intent.getStringExtra(LaunchToken.EXTRA)
        fun signed(key: String) = LaunchToken.of(context).verify(LaunchToken.notifyAction(action, key), token)
        when (action) {
            ACTION_STOP -> if (signed("run")) AppGraph.runner.stop()
            ACTION_APPROVE, ACTION_DENY, ACTION_OPTION -> {
                val key = intent.getStringExtra(EXTRA_KEY) ?: return
                val option = intent.getIntExtra(EXTRA_OPTION, -1)
                if (!signed(if (action == ACTION_OPTION) "$key-$option" else key)) return
                val button = when (action) {
                    ACTION_APPROVE -> NeedsOk.Button.Approve
                    ACTION_DENY -> NeedsOk.Button.Deny
                    else -> NeedsOk.Button.Option(option)
                }
                // Answered like the Live call answers it; a card that is gone or changed is left alone.
                if (!AppGraph.runner.answerFromNotification(key, button)) {
                    Notifier.cancelNeedsOk(context)
                    toast(context, tr("That request is no longer waiting", "이미 끝난 요청이에요"))
                }
            }
            ACTION_COPY -> {
                val id = intent.getLongExtra(EXTRA_CONVERSATION, -1L).takeIf { it >= 0 } ?: return
                if (!signed(id.toString())) return
                val pending = goAsync()
                CoroutineScope(Dispatchers.Default).launch {
                    try {
                        // The newest answer is read from the conversation, so the intent never carries reply text.
                        val answer = AppGraph.chats.messages(id).first().lastOrNull { it.role == MessageRole.ASSISTANT }?.text
                        if (answer != null) withContext(Dispatchers.Main) { copyToClipboard(context, NotifyText.plain(answer)) }
                    } catch (e: Exception) {
                        Log.w(TAG, "copy failed: ${e.javaClass.simpleName}")
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    private fun copyToClipboard(context: Context, text: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(APP_NAME, text))
        // Android 13+ shows its own confirmation.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast(context, tr("Copied", "복사했어요"))
    }

    private fun toast(context: Context, text: String) {
        val app = context.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(app, text, Toast.LENGTH_SHORT).show() }
    }

    companion object {
        private const val TAG = "NotifyActions"
        const val ACTION_STOP = "com.deep.dive.notify.STOP"
        const val ACTION_APPROVE = "com.deep.dive.notify.APPROVE"
        const val ACTION_DENY = "com.deep.dive.notify.DENY"
        const val ACTION_OPTION = "com.deep.dive.notify.OPTION"
        const val ACTION_COPY = "com.deep.dive.notify.COPY"
        const val EXTRA_KEY = "com.deep.dive.extra.CARD_KEY"
        const val EXTRA_OPTION = "com.deep.dive.extra.OPTION"
        const val EXTRA_CONVERSATION = "com.deep.dive.extra.CONVERSATION"
    }
}
