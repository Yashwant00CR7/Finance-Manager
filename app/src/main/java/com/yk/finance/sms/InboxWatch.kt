package com.yk.finance.sms

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.yk.finance.FinanceApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Scans the inbox shortly after anything is added to it, with the app closed.
 *
 * The second line behind [SmsReceiver]. Android watches the inbox itself and starts this job,
 * so it does not depend on the broadcast a power-saving mode drops. The wait gives the live
 * receiver time to handle the message first, and then the scan finds nothing left to do.
 */
class InboxWatch : JobService() {

    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = CoroutineScope(Dispatchers.IO).launch {
            (application as FinanceApplication).catchUpNow()
            // A watch fires once. Scheduling the next in place of finishing this one is what
            // Android asks for, so a message landing during the scan is not missed.
            schedule(this@InboxWatch)
        }
        return true
    }

    /** True: run again, because the scan was cut short. */
    override fun onStopJob(params: JobParameters): Boolean {
        val unfinished = work?.isActive == true
        work?.cancel()
        return unfinished
    }

    companion object {
        private const val JOB_ID = 4301
        private const val SETTLE_MILLIS = 30_000L
        private const val LATEST_MILLIS = 5 * 60_000L

        fun ensure(context: Context) {
            if (!canReadInbox(context)) return
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) == null) schedule(context)
        }

        private fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            runCatching {
                scheduler.schedule(
                    JobInfo.Builder(JOB_ID, ComponentName(context, InboxWatch::class.java))
                        .addTriggerContentUri(
                            JobInfo.TriggerContentUri(
                                Uri.parse("content://sms"),
                                JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS,
                            ),
                        )
                        .setTriggerContentUpdateDelay(SETTLE_MILLIS)
                        .setTriggerContentMaxDelay(LATEST_MILLIS)
                        .build(),
                )
            }.onFailure { Log.e("InboxWatch", "could not watch the inbox", it) }
        }
    }
}

/**
 * Scans after a restart and after an update.
 *
 * Messages that arrive between switching on and the first unlock are not delivered to apps,
 * and a restart also forgets the watch above. An update may bring a parser that can read what
 * the last one could not.
 */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as FinanceApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try { app.catchUpNow() } finally { pending.finish() }
        }
    }
}
