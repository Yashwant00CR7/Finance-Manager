package com.yk.finance.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.yk.finance.domain.InboxSms
import com.yk.finance.domain.InboxSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun canReadInbox(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
        PackageManager.PERMISSION_GRANTED

/**
 * The phone's SMS inbox, read through the system provider.
 *
 * Only the inbox, never sent messages or drafts, and only four columns. Multipart messages
 * are already joined here, which matches what the live receiver builds from its PDUs.
 *
 * Throws when the inbox cannot be read. It used to answer with an empty list, and the scan
 * took that for "no new messages", moved its place forward and never looked there again.
 */
class InboxReader(private val context: Context) : InboxSource {

    override suspend fun messagesSince(fromMillis: Long): List<InboxSms> = withContext(Dispatchers.IO) {
        check(canReadInbox(context)) { "no permission to read the inbox" }
        val projection = arrayOf(
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.DATE_SENT,
        )
        val out = mutableListOf<InboxSms>()
        val cursor = checkNotNull(
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                projection,
                "${Telephony.Sms.DATE} > ?",
                arrayOf(fromMillis.toString()),
                "${Telephony.Sms.DATE} ASC",
            ),
        ) { "the inbox did not answer" }
        cursor.use { c ->
            val address = c.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
            val body = c.getColumnIndexOrThrow(Telephony.Sms.BODY)
            val date = c.getColumnIndexOrThrow(Telephony.Sms.DATE)
            val sent = c.getColumnIndexOrThrow(Telephony.Sms.DATE_SENT)
            while (c.moveToNext()) {
                out += InboxSms(
                    sender = c.getString(address).orEmpty(),
                    body = c.getString(body).orEmpty(),
                    sentAt = c.getLong(sent),
                    receivedAt = c.getLong(date),
                )
            }
        }
        out
    }
}
