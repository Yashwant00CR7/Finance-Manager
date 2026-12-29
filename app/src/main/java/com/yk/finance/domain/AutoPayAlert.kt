package com.yk.finance.domain

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.yk.finance.data.AutoPay

/**
 * Says that an auto pay was set up or cancelled.
 *
 * Sent once per message, and never before a payment: the bank's "will be debited" notices are
 * ignored on purpose, and the payment itself is announced like any other when it happens.
 */
object AutoPayAlert {

    private const val CHANNEL_ID = "auto_pays"
    private const val ID_BASE = 6_000
    private const val ID_SPAN = 200

    fun compose(autoPay: AutoPay): Announcement {
        if (autoPay.endedAt != null) {
            return Announcement("Auto pay cancelled: ${autoPay.merchant}", "It should not take any more payments.")
        }
        val limit = autoPay.limitPaise?.let { "Up to ${formatRupees(it)} each time. " }.orEmpty()
        val check = if (autoPay.isGuess) "Please check it in Analysis." else "Its payments will be listed in Analysis."
        return Announcement("Auto pay set up: ${autoPay.merchant}", limit + check)
    }

    fun notify(context: Context, autoPay: AutoPay) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return

        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Auto pays", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Tells you when an auto pay is set up or cancelled"
            },
        )

        val id = ID_BASE + (autoPay.id % ID_SPAN).toInt()
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            ?.let {
                PendingIntent.getActivity(
                    context, id, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        val said = compose(autoPay)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_agenda)
            .setContentTitle(said.title)
            .setContentText(said.body)
            .setAutoCancel(true)
            .apply { open?.let(::setContentIntent) }
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
    }
}
