package com.samourai.sentinel.util

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.samourai.sentinel.R

/**
 * Payment notifications and Hide as Tasks. The system prints the app
 * name, Sentinel, above every notification, so a payment alert gives the
 * app away. While the icon is hidden none is posted, and the ones already
 * showing are cleared when the user hides. Import and Tor notifications
 * are not touched.
 */
object PaymentNotifications {

    const val CHANNEL_ID = "PAYMENTS_CHANNEL"

    /** Marks notifications posted from here, for [clearPosted]. */
    const val TAG = "payment"

    fun shouldPost(hideAsTasks: Boolean): Boolean = !hideAsTasks

    /**
     * A notification is a payment one when it carries [TAG], or when it
     * sits on the payments channel (API 26+). The channel check also
     * catches ones posted by an earlier version, before the tag existed.
     */
    fun isPayment(tag: String?, channelId: String?): Boolean =
        tag == TAG || channelId == CHANNEL_ID

    /**
     * Posts the payment notification, unless Hide as Tasks is on.
     * @return true when it was posted
     */
    fun post(
        context: Context,
        id: Int,
        formattedAmount: String,
        streetMode: Boolean,
        hideAsTasks: Boolean,
        contentIntent: () -> PendingIntent,
    ): Boolean {
        if (!shouldPost(hideAsTasks)) return false
        val contentText = PaymentNotificationPrivacy.privateText(formattedAmount, streetMode)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sentinel)
            .setContentTitle(PaymentNotificationPrivacy.TITLE)
            .setContentText(contentText)
            .setTicker(PaymentNotificationPrivacy.TICKER)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        PaymentNotificationPrivacy.applyLockScreenPrivacy(
            builder,
            context,
            CHANNEL_ID,
            R.drawable.ic_sentinel,
            PaymentNotificationPrivacy.TITLE,
        )
        builder.setContentIntent(contentIntent())
        NotificationManagerCompat.from(context).notify(TAG, id, builder.build())
        return true
    }

    /**
     * Cancels every payment notification still showing.
     * @return how many were cancelled
     */
    fun clearPosted(context: Context): Int {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return 0
        var cleared = 0
        for (active in manager.activeNotifications) {
            val channel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                active.notification.channelId
            } else {
                null
            }
            if (isPayment(active.tag, channel)) {
                manager.cancel(active.tag, active.id)
                cleared++
            }
        }
        return cleared
    }
}
