package com.deep.dive.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import com.deep.dive.BuildConfig.APP_NAME
import com.deep.dive.log.Log
import com.deep.dive.R
import com.deep.dive.app.ChatCard
import com.deep.dive.auth.PlanConfig
import com.deep.dive.i18n.tr
import com.deep.dive.ui.LaunchToken
import com.deep.dive.ui.MainActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Every notification deep-dive posts goes through here: one set of channels, one look (the app's mark as the
 * status-bar icon, the accent colour, a timestamp). Inside the quiet hours,
 * channels that may make a sound go to [QuietChannel] instead.
 */
object Notifier {
    private const val TAG = "Notifier"

    /** The app's accent (ui/theme: accent), used to tint the icon and the action buttons. */
    private const val ACCENT = 0xFFE4572E.toInt()

    /** The ids are the ones the app always used, so the user's per-channel settings survive. */
    enum class Channel(val id: String, val importance: Int, private val en: String, private val ko: String, val quietable: Boolean = true) {
        RESULTS("phoneuse_results", NotificationManager.IMPORTANCE_DEFAULT, "Task results", "작업 결과"),
        NEEDS_OK("phoneuse_needs_ok", NotificationManager.IMPORTANCE_HIGH, "Needs your OK", "확인 필요"),
        PROGRESS("phoneuse_progress", NotificationManager.IMPORTANCE_LOW, "Running task", "진행 중인 작업", quietable = false),
        ;

        val label: String get() = tr(en, ko)
    }

    const val TAG_RESULT = "result"
    private const val TAG_NEEDS_OK = "needs_ok"
    private const val TAG_PROGRESS = "progress"
    private const val GROUP_RESULTS = "com.deep.dive.RESULTS"
    private const val RESULTS_SUMMARY_ID = 0
    private val retiredChannelsGone = AtomicBoolean(false)
    private val RETIRED_CHANNELS = listOf(
        "phoneuse_usage", "phoneuse_routines", "phoneuse_daily_summary", "phoneuse_nudges", "phoneuse_reminders",
    )

    /** Id of a result that has no conversation (a run that failed before it had one); never the group summary's. */
    const val NO_CONVERSATION_ID = Int.MIN_VALUE

    fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /**
     * A builder with the app's look on [channel] (created or renamed on the way): icon, accent and a timestamp.
     * [quiet]: inside the quiet hours, so it arrives without sound.
     */
    fun builder(context: Context, channel: Channel, quiet: Boolean = false): Notification.Builder {
        val nm = context.getSystemService(NotificationManager::class.java)
        // Upgraded installs keep the channels of features that are gone.
        if (retiredChannelsGone.compareAndSet(false, true)) RETIRED_CHANNELS.forEach { nm?.deleteNotificationChannel(it) }
        nm?.createNotificationChannel(NotificationChannel(channel.id, channel.label, channel.importance))
        val id = if (nm != null && channel.quietable) QuietChannel.pick(nm, quiet, channel.id) else channel.id
        return Notification.Builder(context, id)
            .setSmallIcon(R.drawable.ic_stat_phoneuse)
            .setColor(ACCENT)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
    }

    /** Posts [notification]; false when notifications are off (or were turned off just now). */
    fun post(context: Context, tag: String?, id: Int, notification: Notification): Boolean {
        if (!canPost(context)) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return try {
            nm.notify(tag, id, notification)
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "notification refused")
            false
        }
    }

    fun cancel(context: Context, tag: String?, id: Int) {
        context.getSystemService(NotificationManager::class.java)?.cancel(tag, id)
    }

    /** Tapping any notification opens the app on the Live screen. */
    private fun open(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0, MainActivity.openLiveIntent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    // ---- results ---------------------------------------------------------------------------------

    /**
     * A finished run: the conversation's title, the answer's first line, and the whole answer (trimmed, without
     * Markdown marks) when expanded. With a conversation it offers Copy. Results stack per conversation and group together. Returns false when not posted.
     * [planUsageLimit]: the run met the ChatGPT plan's usage limit, so Manage usage comes first.
     */
    fun result(
        context: Context,
        conversationId: Long?,
        title: String?,
        answer: String,
        quiet: Boolean,
        planUsageLimit: Boolean = false,
        /** A later result with the same id takes this one's place. */
        id: Int = conversationId?.toInt() ?: NO_CONVERSATION_ID,
    ): Boolean {
        if (!canPost(context)) return false
        val plain = NotifyText.plain(answer).ifBlank { answer.trim() }
        val builder = builder(context, Channel.RESULTS, quiet)
            .setContentTitle(NotifyText.title(title, APP_NAME))
            .setContentText(NotifyText.firstLine(plain))
            .setStyle(Notification.BigTextStyle().bigText(NotifyText.clip(plain, NotifyText.BIG_CHARS)))
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(open(context))
            .setAutoCancel(true)
            .setGroup(GROUP_RESULTS)
        if (planUsageLimit) builder.addAction(manageUsageAction(context))
        if (conversationId != null) {
            builder.addAction(
                Notification.Action.Builder(
                    null as Icon?, tr("Copy", "복사"),
                    broadcast(context, NotifyActionReceiver.ACTION_COPY, conversationId.toString()) {
                        putExtra(NotifyActionReceiver.EXTRA_CONVERSATION, conversationId)
                    },
                ).build(),
            )
        }
        if (!post(context, TAG_RESULT, id, builder.build())) return false
        postResultsSummary(context, quiet)
        return true
    }

    /** Opens where the user sees and manages the ChatGPT plan usage this app spends. */
    fun manageUsageAction(context: Context): Notification.Action {
        val page = Intent(Intent.ACTION_VIEW, Uri.parse(PlanConfig.MANAGE_USAGE_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(context, 0, page, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(null as Icon?, tr("Manage usage", "사용량 관리"), pending).build()
    }

    /** The group's header once two or more results are showing; Android draws a lone result without one. */
    private fun postResultsSummary(context: Context, quiet: Boolean) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val shown = try {
            nm.activeNotifications.count { it.notification.group == GROUP_RESULTS && it.id != RESULTS_SUMMARY_ID }
        } catch (e: Exception) {
            0
        }
        if (shown < 2) return
        val summary = builder(context, Channel.RESULTS, quiet)
            .setContentTitle(tr("$shown results", "결과 ${shown}개"))
            .setContentText(tr("$shown tasks finished", "작업 ${shown}개가 끝났어요"))
            .setStyle(Notification.InboxStyle().setSummaryText(tr("Results", "작업 결과")))
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(open(context))
            .setGroup(GROUP_RESULTS)
            .setGroupSummary(true)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .build()
        post(context, TAG_RESULT, RESULTS_SUMMARY_ID, summary)
    }

    // ---- needs your OK ---------------------------------------------------------------------------

    /**
     * A question waiting while nobody is looking. A confirmation gets Approve and Deny (Approve only for
     * sends and changes, and only after unlocking: money, security and delete get "Review", which opens the card
     * in the app; see [NeedsOk.inlineApprove]). A question with a few options gets one button per option.
     */
    fun needsOk(context: Context, card: ChatCard, title: String?, quiet: Boolean): Boolean {
        if (!canPost(context)) return false
        val key = NeedsOk.key(card)
        val tap = open(context)
        val text = NotifyText.plain(NeedsOk.text(card))
        val heading = when (card) {
            is ChatCard.Confirm -> tr("Needs your OK", "확인이 필요해요")
            is ChatCard.Ask -> tr("Question for you", "물어볼 게 있어요")
            is ChatCard.HandOff -> tr("Your turn", "직접 해 주세요")
        }
        val builder = builder(context, Channel.NEEDS_OK, quiet)
            .setContentTitle(title?.let { "$heading · ${NotifyText.title(it, "")}" } ?: heading)
            .setContentText(NotifyText.firstLine(text))
            .setStyle(Notification.BigTextStyle().bigText(NotifyText.clip(text, NotifyText.BIG_CHARS)))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(tap)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
        when (card) {
            is ChatCard.Confirm -> {
                if (NeedsOk.inlineApprove(card.category)) {
                    builder.addAction(answerAction(context, tr("Approve", "허용"), NotifyActionReceiver.ACTION_APPROVE, key, null))
                } else {
                    // Money, security, delete: approving takes the whole card in the app, never a shade button.
                    builder.addAction(Notification.Action.Builder(null as Icon?, tr("Review", "확인하러 가기"), tap).build())
                }
                builder.addAction(answerAction(context, tr("Deny", "거부"), NotifyActionReceiver.ACTION_DENY, key, null))
            }
            is ChatCard.Ask -> {
                val options = NeedsOk.options(card)
                options.forEachIndexed { i, option ->
                    builder.addAction(answerAction(context, NotifyText.clip(option, 24), NotifyActionReceiver.ACTION_OPTION, key, i))
                }
                if (options.isEmpty()) builder.addAction(Notification.Action.Builder(null as Icon?, tr("Open", "열기"), tap).build())
            }
            is ChatCard.HandOff -> builder.addAction(Notification.Action.Builder(null as Icon?, tr("Open", "열기"), tap).build())
        }
        return post(context, TAG_NEEDS_OK, 0, builder.build())
    }

    fun cancelNeedsOk(context: Context) = cancel(context, TAG_NEEDS_OK, 0)

    private fun answerAction(context: Context, label: String, action: String, key: String, option: Int?): Notification.Action {
        val pending = broadcast(context, action, option?.let { "$key-$it" } ?: key) {
            putExtra(NotifyActionReceiver.EXTRA_KEY, key)
            if (option != null) putExtra(NotifyActionReceiver.EXTRA_OPTION, option)
        }
        val builder = Notification.Action.Builder(null as Icon?, label, pending)
        // Answering from the lock screen asks to unlock first; the platform enforces it from Android 12.
        if (Build.VERSION.SDK_INT >= 31) builder.setAuthenticationRequired(true)
        return builder.build()
    }

    // ---- running task ----------------------------------------------------------------------------

    /**
     * The run in progress, while the app is not in front: the task's title, the step it is on (the overlay's
     * progress lines), an indeterminate bar, the time since it started, and Stop. Silent; updated in place.
     */
    fun progress(context: Context, title: String, line: String, steps: Int, startedAtWall: Long): Boolean {
        if (!canPost(context)) return false
        val builder = builder(context, Channel.PROGRESS)
            .setContentTitle(NotifyText.title(title, tr("Working", "작업 중")))
            .setContentText(NotifyText.clip(NotifyText.plain(line), NotifyText.LINE_CHARS))
            .setSubText(if (steps > 0) tr("Step $steps", "${steps}단계") else null)
            .setProgress(0, 0, true)
            .setWhen(startedAtWall)
            .setUsesChronometer(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open(context))
            .addAction(
                Notification.Action.Builder(
                    null as Icon?, tr("Stop", "중단"),
                    broadcast(context, NotifyActionReceiver.ACTION_STOP, "run") { },
                ).build(),
            )
        return post(context, TAG_PROGRESS, 0, builder.build())
    }

    fun cancelProgress(context: Context) = cancel(context, TAG_PROGRESS, 0)

    // ---- buttons ---------------------------------------------------------------------------------

    /**
     * A button handled by [NotifyActionReceiver]: explicit, its own data URI per action and [key], and signed with
     * [LaunchToken] like every intent that starts something.
     */
    private fun broadcast(context: Context, action: String, key: String, extras: Intent.() -> Unit): PendingIntent {
        val intent = Intent(context, NotifyActionReceiver::class.java)
            .setAction(action)
            .setData(Uri.parse("phoneuse://notify/$action/$key"))
            .apply(extras)
            .putExtra(LaunchToken.EXTRA, LaunchToken.of(context).sign(LaunchToken.notifyAction(action, key)))
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }
}
