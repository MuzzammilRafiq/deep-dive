package com.deep.dive.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import com.deep.dive.i18n.tr

/**
 * Settings "방해하지 않는 시간": inside the quiet hours deep-dive's notifications go to a low-importance channel,
 * so they arrive without sound or vibration (a channel's importance is what the platform honours).
 */
object QuietChannel {
    private const val ID = "phoneuse_quiet"

    /** [normalId] outside the quiet hours; the quiet channel (created on first use) inside them. */
    fun pick(nm: NotificationManager, quiet: Boolean, normalId: String): String {
        if (!quiet) return normalId
        nm.createNotificationChannel(NotificationChannel(ID, tr("Quiet time", "방해하지 않는 시간"), NotificationManager.IMPORTANCE_LOW))
        return ID
    }
}
