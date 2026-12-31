package com.yk.finance.data

import android.content.Context
import com.yk.finance.domain.SpendingPlan
import java.time.DayOfWeek

/**
 * The handful of settings that are not ledger state.
 *
 * Deliberately not a Room table. These describe how this install behaves, not what
 * happened to your money, so they have no business travelling inside a backup and
 * being restored onto a different phone - and the accuracy counters in particular are
 * a statement about one model on one device.
 */
class Prefs(context: Context) {

    private val store = context.getSharedPreferences("finance.prefs", Context.MODE_PRIVATE)

    /**
     * Whether the model may file a category on its own.
     *
     * On by default. The gate is conservative, every guess is marked as one and every
     * guess is reversible - and a feature that defaults to off collects no evidence
     * about whether it deserved to be on.
     */
    var autoFileCategories: Boolean
        get() = store.getBoolean(KEY_AUTO_FILE, true)
        set(value) = store.edit().putBoolean(KEY_AUTO_FILE, value).apply()

    /**
     * Whether a filed payment announces itself in the shade.
     *
     * On by default - the announcement is the feature. Off exists because the bank's
     * own SMS already chimed a second earlier, and wanting one alert per payment
     * rather than two is a reasonable thing to want.
     */
    var notifyOnRecord: Boolean
        get() = store.getBoolean(KEY_NOTIFY_ON_RECORD, true)
        set(value) = store.edit().putBoolean(KEY_NOTIFY_ON_RECORD, value).apply()

    /**
     * Whether auto pays get their own list and their own notifications.
     *
     * On trial, so it can be turned off without losing anything. Off hides the list and stops
     * the notices. Set-up messages are still written down.
     */
    var showAutoPays: Boolean
        get() = store.getBoolean(KEY_SHOW_AUTO_PAYS, true)
        set(value) = store.edit().putBoolean(KEY_SHOW_AUTO_PAYS, value).apply()

    /** How you want your money to last until payday. Nothing is assumed about savings. */
    var spendingPlan: SpendingPlan
        get() = SpendingPlan(
            goalPaise = store.getLong(KEY_SAVINGS_GOAL, 0),
            savingsAccountId = store.getLong(KEY_SAVINGS_ACCOUNT, -1).takeIf { it >= 0 },
            bigDays = store.getStringSet(KEY_BIG_DAYS, null)
                ?.mapNotNull { name -> DayOfWeek.entries.firstOrNull { it.name == name } }?.toSet()
                ?: SpendingPlan.WEEKEND,
        )
        set(value) = store.edit()
            .putLong(KEY_SAVINGS_GOAL, value.goalPaise)
            .putLong(KEY_SAVINGS_ACCOUNT, value.savingsAccountId ?: -1)
            .putStringSet(KEY_BIG_DAYS, value.bigDays.map { it.name }.toSet())
            .apply()

    /**
     * When the inbox catch-up last finished. Null until the first scan, which is what
     * tells the scan to work out its own starting point from the ledger.
     */
    var lastCatchUpAt: Long?
        get() = store.getLong(KEY_LAST_CATCH_UP, -1).takeIf { it >= 0 }
        set(value) = store.edit().apply {
            if (value == null) remove(KEY_LAST_CATCH_UP) else putLong(KEY_LAST_CATCH_UP, value)
        }.apply()

    /** Whether the one full look back through the inbox has been done. See CatchUpState. */
    var inboxBackfilled: Boolean
        get() = store.getBoolean(KEY_BACKFILLED, false)
        set(value) = store.edit().putBoolean(KEY_BACKFILLED, value).apply()

    /** Guesses a person looked at and accepted. */
    val guessesConfirmed: Int get() = store.getInt(KEY_CONFIRMED, 0)

    /** Guesses a person looked at and changed. */
    val guessesCorrected: Int get() = store.getInt(KEY_CORRECTED, 0)

    fun recordGuessConfirmed() = bump(KEY_CONFIRMED)

    fun recordGuessCorrected() = bump(KEY_CORRECTED)

    private fun bump(key: String) {
        store.edit().putInt(key, store.getInt(key, 0) + 1).apply()
    }

    private companion object {
        const val KEY_AUTO_FILE = "auto_file_categories"
        const val KEY_NOTIFY_ON_RECORD = "notify_on_record"
        const val KEY_SHOW_AUTO_PAYS = "show_auto_pays"
        const val KEY_SAVINGS_GOAL = "savings_goal_paise"
        const val KEY_SAVINGS_ACCOUNT = "savings_account_id"
        const val KEY_BIG_DAYS = "big_spending_days"
        const val KEY_CONFIRMED = "guesses_confirmed"
        const val KEY_CORRECTED = "guesses_corrected"
        const val KEY_LAST_CATCH_UP = "last_catch_up_at"
        const val KEY_BACKFILLED = "inbox_backfilled_2027_01"
    }
}
