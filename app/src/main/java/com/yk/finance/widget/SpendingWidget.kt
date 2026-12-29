package com.yk.finance.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import com.yk.finance.FinanceApplication
import com.yk.finance.MainActivity
import com.yk.finance.R
import com.yk.finance.domain.CycleCalculator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Where a tap on the widget should land. Read by MainActivity. */
object WidgetRoute {
    const val EXTRA = "com.yk.finance.widget.ROUTE"
    const val BUDGETS = "budgets"
    const val ADD_EXPENSE = "add_expense"
    const val INBOX = "inbox"
    const val ACCOUNTS = "accounts"
}

/**
 * Asks every placed widget to redraw.
 *
 * Called from the places that can move the figures rather than on a timer. A widget
 * showing a payment you made two minutes ago as not-yet-recorded is the fastest way to
 * stop believing it, and a 30-minute poll guarantees that happens several times a day.
 *
 * There are three such places:
 *
 *  - SmsReceiver, for everything that lands while the app is closed.
 *  - MainActivity.onStop, for everything you did inside it. This is why no mutation in
 *    the interface needs its own call: the widget lives on the home screen, so you
 *    cannot look at it without backgrounding the app first, and onStop has already run
 *    by then. Plumbing a Context into the ViewModel to beat a redraw nobody can see
 *    would be indirection bought with nothing.
 *  - The date rolling over, which is the one figure that moves with no action at all.
 *
 * A fourth, since power-saving modes can block the first: an inbox catch-up that filed
 * anything redraws the widget when it finishes.
 */
object WidgetRefresh {

    fun request(context: Context) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val ids = manager.getAppWidgetIds(
            ComponentName(context.applicationContext, SpendingWidget::class.java),
        )
        if (ids.isEmpty()) return
        context.applicationContext.sendBroadcast(
            Intent(context.applicationContext, SpendingWidget::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            },
        )
    }
}

/**
 * The home screen widget: today's spending, this salary cycle's, and where it went.
 *
 * Reads the ledger directly rather than caching a figure anywhere. The database is the
 * only thing that knows, and a widget with its own copy of the truth is a widget that
 * can disagree with the app - which is worse than one that is occasionally a second
 * late.
 */
class SpendingWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        render(context, manager, appWidgetIds)
    }

    /**
     * The date changing is the one thing that moves a figure with no user action behind
     * it: "payday in 8 days" is wrong from midnight until something else happens to
     * trigger a redraw, which over a quiet weekend can be two days.
     */
    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            Intent.ACTION_DATE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            ACTION_NEW_DAY,
            -> WidgetRefresh.request(context)
        }
    }

    /**
     * Redraws just after midnight, when "today" becomes a different day.
     *
     * Android stopped sending the date-changed broadcast to closed apps in version 8, so
     * without this the widget would show yesterday's spending as today's until the next bank
     * message. The alarm does not wake the phone: it runs when the phone next wakes anyway,
     * which is before anyone can look at the widget.
     */
    private fun scheduleNewDay(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val tomorrow = CycleCalculator.toLocalDate(System.currentTimeMillis()).plusDays(1)
        alarms.set(
            AlarmManager.RTC,
            CycleCalculator.startOfDayMillis(tomorrow) + 1_000,
            PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, SpendingWidget::class.java).setAction(ACTION_NEW_DAY),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
    }

    override fun onDisabled(context: Context) {
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, SpendingWidget::class.java).setAction(ACTION_NEW_DAY),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )?.let { context.getSystemService(AlarmManager::class.java)?.cancel(it) }
    }

    private companion object {
        const val ACTION_NEW_DAY = "com.yk.finance.widget.NEW_DAY"
    }

    private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
        if (ids.isEmpty()) return
        val app = context.applicationContext as? FinanceApplication ?: return
        // A power-saving mode that kept bank messages from the app kept them from the
        // widget too. Any redraw is a chance to recover them: the scan redraws the widget
        // again if it filed anything, and finds nothing new the second time, so it settles.
        app.requestCatchUp()
        scheduleNewDay(context)
        val pending = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val views = build(context, snapshot(app))
                ids.forEach { manager.updateAppWidget(it, views) }
            } catch (t: Throwable) {
                // A widget that fails to draw keeps whatever it last drew, which is
                // stale but readable. Crashing the provider would leave a grey box.
            } finally {
                pending.finish()
            }
        }
    }

    /** Same figures as the app's Budgets screen. See [WidgetFigures]. */
    private suspend fun snapshot(app: FinanceApplication): WidgetState.Snapshot =
        WidgetFigures.read(
            app.dao,
            System.currentTimeMillis(),
            app.prefs.spendingPlan,
        )

    private fun build(context: Context, state: WidgetState.Snapshot): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_spending).apply {
            setTextViewText(R.id.widget_period, state.periodLabel)
            setTextViewText(R.id.widget_payday, " · ${WidgetState.paydayText(state.daysToPayday)}")
            setTextViewText(R.id.widget_balance, "Bal ${WidgetState.shortRupees(state.totalBalancePaise)}")
            setTextViewText(R.id.widget_today, WidgetState.shortRupees(state.todayPaise))
            val safe = state.safe
            setTextViewText(R.id.widget_safe, safe?.let { WidgetState.shortRupees(it.amountPaise.coerceAtLeast(0)) } ?: "–")
            setTextViewText(R.id.widget_safe_label, safe?.label ?: "safe to spend")

            setViewVisibility(R.id.widget_bar, if (state.hasBar && !state.exceeded) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.widget_bar_over, if (state.exceeded) View.VISIBLE else View.GONE)
            setProgressBar(
                if (state.exceeded) R.id.widget_bar_over else R.id.widget_bar, 100, state.barPercent, false,
            )
            val spent = WidgetState.shortRupees(state.spentPaise)
            setTextViewText(
                R.id.widget_left,
                when {
                    !state.hasBar -> "$spent spent this cycle"
                    state.exceeded -> "$spent, over by ${WidgetState.shortRupees(state.overPaise)}"
                    // Says which ceiling it is: one you set, or simply what came in.
                    else -> "$spent of ${WidgetState.shortRupees(state.ceilingPaise)}" +
                        if (state.ceiling == WidgetState.Ceiling.INCOME) " income" else ""
                },
            )

            setTextViewText(
                R.id.widget_categories,
                if (state.topCategories.isEmpty()) "Nothing spent yet this cycle"
                else state.topCategories.joinToString("  ·  ") {
                    "${it.name} ${WidgetState.shortRupees(it.amountPaise)}"
                },
            )

            setOnClickPendingIntent(R.id.widget_root, open(context, WidgetRoute.BUDGETS))
            setOnClickPendingIntent(R.id.widget_balance, open(context, WidgetRoute.ACCOUNTS))
            setOnClickPendingIntent(R.id.widget_add, open(context, WidgetRoute.ADD_EXPENSE))
        }

    /**
     * Distinct request codes per route, because PendingIntents with the same code and
     * matching filters are the *same* intent - both taps would open whichever was
     * registered last, and the bug only shows up on a real home screen.
     */
    private fun open(context: Context, route: String): PendingIntent = PendingIntent.getActivity(
        context,
        route.hashCode(),
        Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(WidgetRoute.EXTRA, route)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
