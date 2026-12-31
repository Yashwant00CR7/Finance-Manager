package com.yk.finance.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import java.util.Locale
import java.time.format.TextStyle
import java.time.DayOfWeek
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.clickable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.yk.finance.FinanceApplication
import com.yk.finance.domain.CatchUpAlert
import com.yk.finance.domain.CycleCalculator
import com.yk.finance.ui.theme.LocalMoneyColors
import kotlinx.coroutines.launch

/**
 * Settings, and the one place the salary machinery explains itself.
 *
 * The cycle list is the app's own idea of a month: every screen counts from payday to
 * payday. It is shown because which of those dates were seen and which were worked out is
 * worth reading on its own.
 */
@Composable
fun SettingsSection(vm: FinanceViewModel, state: UiState) {
    val cycles by vm.salaryCycles.collectAsState()
    val money = LocalMoneyColors.current
    val smsGranted = rememberSmsPermissionGranted()
    val inboxGranted = rememberInboxReadGranted()
    val autoFile by vm.autoFile.collectAsState()
    val guessStats by vm.guessStats.collectAsState()
    val guessCount by vm.guessCount.collectAsState()
    val notifyOnRecord by vm.notifyOnRecord.collectAsState()
    val showAutoPays by vm.showAutoPays.collectAsState()
    val ignored by vm.ignoredAccounts.collectAsState()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!smsGranted) MissingSmsPermissionCard() else if (!inboxGranted) MissingInboxReadCard()

        if (inboxGranted) MissedMessagesCard()

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Announce every payment", fontWeight = FontWeight.Bold)
                        Text(
                            "Posts a notification the moment a bank message is filed, saying " +
                                "what was recorded and where it went. A payment the app cannot " +
                                "categorise asks you a question instead, so nothing arrives " +
                                "twice. Transfers between your own accounts stay quiet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = money.muted,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = notifyOnRecord, onCheckedChange = vm::setNotifyOnRecord)
                }
            }
        }

        SpendingPlanCard(vm, state)

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto pay list (trial)", fontWeight = FontWeight.Bold)
                        Text(
                            "Lists your auto pays in Analysis with everything each has taken, and " +
                                "tells you when one is set up or cancelled. Turn it off if it is not " +
                                "useful. The payments stay in your records either way.",
                            style = MaterialTheme.typography.bodySmall,
                            color = money.muted,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = showAutoPays, onCheckedChange = vm::setShowAutoPays)
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Guess categories", fontWeight = FontWeight.Bold)
                        Text(
                            "Some banks send no payee, so about a quarter of spending has nothing to " +
                                "match a rule against. When a payment resembles ones you have " +
                                "already filed, the app files it the same way and marks it as a " +
                                "guess. Turning this off still puts the likely category first in " +
                                "the picker - it only stops the app filing anything itself.",
                            style = MaterialTheme.typography.bodySmall,
                            color = money.muted,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = autoFile, onCheckedChange = vm::setAutoFile)
                }
                Spacer(Modifier.height(10.dp))
                // The honest number, or an honest refusal to quote one. Five is not a
                // sample; reporting "100% correct" off two guesses would be worse than
                // saying nothing, because it invites trust the app has not earned.
                Text(
                    when {
                        guessStats.hasEnoughToReport ->
                            "Right ${guessStats.confirmed} of ${guessStats.total} times you have checked."
                        guessStats.total > 0 ->
                            "You have checked ${guessStats.total} so far - too few to quote a figure."
                        else ->
                            "No guesses checked yet."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = money.muted,
                )
                if (guessCount > 0) {
                    Text(
                        "$guessCount waiting to be checked - filter Records by \"Guessed categories " +
                            "only\" to sweep them.",
                        style = MaterialTheme.typography.bodySmall,
                        color = money.muted,
                    )
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("Payday", fontWeight = FontWeight.Bold)
                Text(
                    "Every total runs from payday to payday. If your salary lands up to ${CycleCalculator.EARLY_SALARY_DAYS} days early, the cycle " +
                        "starts then instead. A cycle marked estimated had no salary credit to " +
                        "confirm it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = money.muted,
                )
                PaydayPicker(state.cycle?.paydayDay ?: CycleCalculator.LAST_WEEKDAY, vm::setPaydayDay)
                Spacer(Modifier.height(10.dp))
                cycles.reversed().take(14).forEach { period ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text(period.label, Modifier.weight(1f))
                        Text(
                            periodRangeText(period),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (period.inferred) money.expense else money.muted,
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                cycles.lastOrNull { it.isOpen }?.let { current ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        buildString {
                            append("Next payday: ")
                            append(CycleCalculator.nextPayday(current.startMillis, state.cycle?.paydayDay ?: CycleCalculator.LAST_WEEKDAY).format(FULL_DATE))
                            if (state.cycle?.salaryAmountPaise == null) {
                                append(" · tag a salary credit so an early one is noticed")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = money.muted,
                    )
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("Rename accounts", fontWeight = FontWeight.Bold)
                Text(
                    "The bank and masked digits stay as the bank prints them; only the name you " +
                        "read changes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = money.muted,
                )
                Spacer(Modifier.height(8.dp))
                state.accounts.forEach { account ->
                    var name by remember(account.id) { mutableStateOf(account.displayName) }
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text("${account.bank} ..${account.accountToken}") },
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = { vm.rename(account, name) }) { Text("Save") }
                    }
                }
            }
        }

        // Only when there is something to undo. Every entry here is a bank account whose
        // payments the app is deliberately not recording, and that has to stay findable -
        // otherwise a box ticked while deleting one account looks, months later, exactly
        // like a parser that has stopped working.
        if (ignored.isNotEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Ignored accounts", fontWeight = FontWeight.Bold)
                    Text(
                        "Messages for these are dropped as they arrive. Tracking one again picks " +
                            "up from its next message; nothing missed in between comes back.",
                        style = MaterialTheme.typography.bodySmall,
                        color = money.muted,
                    )
                    Spacer(Modifier.height(8.dp))
                    ignored.forEach { account ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(account.displayName)
                                Text(
                                    "${account.bank} ..${account.accountToken}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = money.muted,
                                )
                            }
                            TextButton(onClick = { vm.trackAgain(account) }) { Text("Track again") }
                        }
                    }
                }
            }
        }
    }
}

/** The person's own way to say "something is missing", and an answer that shows what was looked at. */
@Composable
private fun MissedMessagesCard() {
    val app = LocalContext.current.applicationContext as FinanceApplication
    val scope = rememberCoroutineScope()
    var looking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Missing a payment?", fontWeight = FontWeight.Bold)
            Text(
                "Looks through the last 60 days of messages on this phone. Anything not in your " +
                    "records is added, or put in the Inbox if it needs a check. Payments you " +
                    "deleted may be offered there again.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalMoneyColors.current.muted,
            )
            Spacer(Modifier.height(8.dp))
            Button(
                enabled = !looking,
                onClick = {
                    looking = true
                    scope.launch {
                        result = CatchUpAlert.describe(app.catchUpNow(thorough = true))
                        looking = false
                    }
                },
            ) { Text(if (looking) "Looking..." else "Look for missed messages") }
            result?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun PaydayPicker(paydayDay: Int, onChange: (Int) -> Unit) {
    val lastWeekday = paydayDay == CycleCalculator.LAST_WEEKDAY
    var typed by remember(lastWeekday) { mutableStateOf(if (lastWeekday) "" else paydayDay.toString()) }

    Row(
        Modifier.fillMaxWidth().clickable { onChange(CycleCalculator.LAST_WEEKDAY) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = lastWeekday, onClick = { onChange(CycleCalculator.LAST_WEEKDAY) })
        Text("Last weekday of the month")
    }
    Row(
        Modifier.fillMaxWidth().clickable { if (lastWeekday) onChange(1) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = !lastWeekday, onClick = { if (lastWeekday) onChange(1) })
        Text("The same date every month")
    }
    if (!lastWeekday) {
        OutlinedTextField(
            value = typed,
            onValueChange = { text ->
                typed = text.filter(Char::isDigit).take(2)
                typed.toIntOrNull()?.takeIf { it in 1..31 }?.let(onChange)
            },
            label = { Text("Day, 1 to 31. 31 means the last day") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** What safe to spend is worked out from: the saving, where it goes, and the big days. */
@Composable
private fun SpendingPlanCard(vm: FinanceViewModel, state: UiState) {
    val plan by vm.spendingPlan.collectAsState()
    var amount by remember { mutableStateOf(if (plan.goalPaise > 0) (plan.goalPaise / 100).toString() else "") }
    val muted = LocalMoneyColors.current.muted

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Safe to spend", fontWeight = FontWeight.Bold)
            Text(
                "Pick the days you spend the most. The money left until payday is planned around " +
                    "them, after keeping back what your other days usually cost.",
                style = MaterialTheme.typography.bodySmall,
                color = muted,
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DayOfWeek.entries.forEach { day ->
                    FilterChip(
                        selected = day in plan.bigDays,
                        onClick = {
                            val days = if (day in plan.bigDays) plan.bigDays - day else plan.bigDays + day
                            vm.setSpendingPlan(plan.copy(bigDays = days))
                        },
                        label = { Text(day.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)) },
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("Monthly saving", fontWeight = FontWeight.Bold)
            Text(
                "Kept out of safe to spend. Money you move into the savings account counts as saved. " +
                    "Other money received there covers payments from it first, and only spending " +
                    "beyond that comes off your saving.",
                style = MaterialTheme.typography.bodySmall,
                color = muted,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = amount,
                onValueChange = { text ->
                    amount = text.filter(Char::isDigit).take(8)
                    vm.setSpendingPlan(plan.copy(goalPaise = (amount.toLongOrNull() ?: 0) * 100))
                },
                label = { Text("Amount to save each month") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            if (plan.goalPaise > 0 && state.bankAccounts.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("Where do you keep it?", style = MaterialTheme.typography.bodyMedium)
                state.bankAccounts.forEach { account ->
                    val choose = { vm.setSpendingPlan(plan.copy(savingsAccountId = account.id)) }
                    Row(
                        Modifier.fillMaxWidth().clickable(onClick = choose),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = account.id == plan.savingsAccountId, onClick = choose)
                        Text(account.displayName)
                    }
                }
            }
        }
    }
}
