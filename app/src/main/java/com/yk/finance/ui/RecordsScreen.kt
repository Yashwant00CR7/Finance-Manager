package com.yk.finance.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yk.finance.data.Txn
import com.yk.finance.data.TxnSource
import com.yk.finance.domain.Ledger
import com.yk.finance.domain.SafeToSpend
import com.yk.finance.domain.formatRupees
import com.yk.finance.parser.Direction
import com.yk.finance.ui.theme.LocalMoneyColors
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * The ledger, grouped by day.
 *
 * Rows lead with the category, as the app this was modelled on does - but the subtitle
 * carries the account *and* the payee, because this ledger is built from bank messages
 * and the payee is the only thing that distinguishes two 320 Food rows from each other.
 */
@Composable
fun RecordsScreen(
    vm: FinanceViewModel,
    state: UiState,
    onOpenInbox: () -> Unit,
    onOpenRecord: (Long) -> Unit,
) {
    val rows by vm.visibleTransactions.collectAsState()
    val all by vm.periodTransactions.collectAsState()
    val inbox by vm.inboxCount.collectAsState()
    val filter by vm.filter.collectAsState()
    val period by vm.period.collectAsState()
    val safe by vm.safeToSpend.collectAsState()

    val grouped = remember(rows) {
        rows.sortedByDescending { it.occurredAt }
            .groupBy { com.yk.finance.domain.CycleCalculator.toLocalDate(it.occurredAt) }
            .toList()
            .sortedByDescending { it.first }
    }

    LazyColumn(Modifier.fillMaxWidth()) {
        if (inbox > 0) {
            item { InboxBanner(inbox, onOpenInbox) }
        }

        if (period?.isOpen == true && !filter.isActive) {
            safe?.let { item { SafeToSpendCard(it) } }
        }

        if (filter.isActive) {
            item { FilterChipRow(shown = rows.size, total = all.size) }
        }

        if (rows.isEmpty()) {
            item {
                Text(
                    if (all.isEmpty()) {
                        "Nothing in this cycle. Transactions appear the moment a bank message arrives."
                    } else {
                        "No records match this filter."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(24.dp),
                )
            }
        }

        grouped.forEach { (day, dayRows) ->
            item {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            day.format(DAY_HEADER),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        // The rows on screen, so under a filter it is that filter's day.
                        val spent = Ledger.totals(dayRows).expensePaise
                        if (spent > 0) {
                            Text(
                                "Spent ${formatRupees(spent)}",
                                style = MaterialTheme.typography.titleMedium,
                                color = LocalMoneyColors.current.expense,
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    HorizontalDivider()
                }
            }
            items(dayRows, key = { it.id }) { txn ->
                RecordRow(vm, state, txn, onOpenRecord)
            }
        }

        item { Spacer(Modifier.height(96.dp)) }
    }
}

/** The number to check before a weekend, and what it already leaves out. */
@Composable
private fun SafeToSpendCard(safe: SafeToSpend) {
    val money = LocalMoneyColors.current
    val over = safe.amountPaise < 0
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    if (over) "Over the plan" else safe.label.replaceFirstChar { it.uppercase() },
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    formatRupees(abs(safe.amountPaise)),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (over) money.expense else money.income,
                )
            }
            Text(
                buildString {
                    append(formatRupees(safe.moneyLeftPaise.coerceAtLeast(0))).append(" left until payday on ")
                    append(safe.payday.format(PAYDAY))
                    if (safe.autoPaysDuePaise > 0) {
                        append(", after ").append(formatRupees(safe.autoPaysDuePaise)).append(" of auto pays still to come")
                    }
                    append('.')
                    if (safe.ordinaryDayPaise > 0) {
                        append(" ").append(formatRupees(safe.ordinaryDayPaise)).append(" is kept for each other day.")
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = money.muted,
            )
            safe.savings?.let { s ->
                Spacer(Modifier.height(6.dp))
                Text(
                    when {
                        s.onTrack -> "Savings: ${formatRupees(s.keptPaise)} kept in ${s.accountName} this cycle."
                        s.toMovePaise > 0 ->
                            "Savings: ${formatRupees(s.toMovePaise)} still to move to ${s.accountName}. Already left out above."
                        else ->
                            "Savings: ${formatRupees(s.dippedPaise)} taken out of ${s.accountName}, " +
                                "${formatRupees(s.keptPaise)} of ${formatRupees(s.goalPaise)} kept."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (s.onTrack) money.income else money.muted,
                )
            }
        }
    }
}

private val PAYDAY = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH)

@Composable
private fun InboxBanner(count: Int, onOpen: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).clickable(onClick = onOpen),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Warning, null, tint = LocalMoneyColors.current.expense)
            Spacer(Modifier.width(12.dp))
            Text(
                if (count == 1) "1 thing needs your attention" else "$count things need your attention",
                Modifier.weight(1f),
            )
            Icon(Icons.Default.ChevronRight, null)
        }
    }
}

/**
 * How much of the month you are looking at.
 *
 * The header names *what* is filtered and offers the way out; this says *how many*
 * rows survived it. Two different facts, so both are worth having - but the Clear
 * button lives upstairs now, next to the figures it changes.
 */
@Composable
private fun FilterChipRow(shown: Int, total: Int) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Showing $shown of ${total} in this month",
            style = MaterialTheme.typography.bodySmall,
            color = LocalMoneyColors.current.muted,
        )
    }
}

@Composable
private fun RecordRow(
    vm: FinanceViewModel,
    state: UiState,
    txn: Txn,
    onOpen: (Long) -> Unit,
) {
    val money = LocalMoneyColors.current
    var menuOpen by remember { mutableStateOf(false) }
    var splitWith by remember { mutableStateOf<Long?>(null) }
    val account = state.accountById(txn.accountId)
    val category = state.categoryById(txn.categoryId)
    val isTransfer = txn.transferGroupId != null || txn.source == TxnSource.TRANSFER_LEG
    val uncategorised = category == null && Ledger.isExpense(txn)
    // Any payment can be moved to the right category from here, and the app remembers it for
    // that payee. A part of a split bill is left to its own sheet, where the parts must add up.
    val canRefile = Ledger.isExpense(txn) && txn.splitGroupId == null

    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onOpen(txn.id) }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isTransfer) {
            IconBubble("atm", "#546E7A")
        } else {
            IconBubble(
                iconKey = category?.iconKey ?: state.iconKeyFor(txn.categoryId),
                colourHex = category?.colourHex ?: state.colourFor(txn.categoryId),
            )
        }

        Spacer(Modifier.width(14.dp))

        Column(Modifier.weight(1f)) {
            Row(
                if (canRefile) Modifier.clickable { menuOpen = true } else Modifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    when {
                        isTransfer -> "Self Transfer"
                        else -> state.categoryName(txn.categoryId)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = if (uncategorised) money.muted else MaterialTheme.colorScheme.onSurface,
                )
                // Never dressed up as a decision. A category the model chose reads
                // differently from one you chose, for the same reason a cycle boundary
                // says "start estimated" - a guess presented as a fact is the one way
                // a ledger stops being believed.
                if (canRefile) {
                    Icon(Icons.Default.ArrowDropDown, "Change category", tint = money.muted)
                    Box {
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            // The model's best few float to the top; everything below keeps
                            // the order it always had, because a list that reshuffles
                            // completely is harder to use than one that never moves.
                            val suggested = remember(menuOpen, txn.id) {
                                if (menuOpen) vm.suggestedCategoryIds(txn) else emptyList()
                            }
                            val ranked = remember(suggested, state.expenseCategories) {
                                val order = suggested.withIndex().associate { (at, id) -> id to at }
                                state.expenseCategories.sortedBy { order[it.id] ?: Int.MAX_VALUE }
                            }
                            ranked.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.name) },
                                    leadingIcon = {
                                        IconBubble(option.iconKey, option.colourHex, size = 24.dp)
                                    },
                                    onClick = {
                                        menuOpen = false
                                        // Picking a category that means somebody else's
                                        // money is already half of "how much of it was
                                        // theirs", so the sheet opens rather than filing
                                        // the whole amount under it. Every other category
                                        // stays the single tap it has always been.
                                        if (state.splitsOnPick(option.id)) {
                                            splitWith = option.id
                                        } else {
                                            vm.categorise(txn, option.id)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                if (txn.categoryWasInferred) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "guessed",
                        style = MaterialTheme.typography.labelSmall,
                        color = money.muted,
                    )
                }
            }
            Text(
                buildString {
                    append(account?.displayName ?: "Unknown account")
                    val detail = txn.payee?.takeIf { it.isNotBlank() && it != "Transfer" }
                        ?: txn.note?.takeIf { it.isNotBlank() }
                    detail?.let { append(" · ").append(it) }
                },
                style = MaterialTheme.typography.bodySmall,
                color = money.muted,
            )
            // Categorising from the list is one tap; opening the record to do it would
            // be four, which is how spending goes unlabelled for a month. A guess gets
            // the same treatment - accepting one has to be cheaper than ignoring it,
            // or the review queue is where guesses go to be forgotten.
            if (uncategorised || txn.categoryWasInferred) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (txn.categoryWasInferred) {
                        // Deliberately does not mint a payee rule: the model earned
                        // this row, and a glance should not become a commitment.
                        AssistChip(
                            onClick = { vm.confirmGuess(txn) },
                            label = { Text("Keep") },
                        )
                    }
                    AssistChip(
                        onClick = { menuOpen = true },
                        label = { Text(if (txn.categoryWasInferred) "Change" else "Set category") },
                    )
                }
            }
        }

        Spacer(Modifier.width(8.dp))

        Column(horizontalAlignment = Alignment.End) {
            Text(
                (if (txn.direction == Direction.DEBIT) "-" else "") + formatRupees(txn.amountPaise),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = when {
                    isTransfer || txn.source == TxnSource.ADJUSTMENT -> money.muted
                    txn.direction == Direction.DEBIT -> money.expense
                    else -> money.income
                },
            )
            if (!txn.countsAsSpending && txn.direction == Direction.DEBIT) {
                // Makes the transfer model legible: a 3,000 move between your own
                // accounts must not read as a 3,000 expense.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.SwapHoriz,
                        null,
                        tint = money.muted,
                        modifier = Modifier.width(14.dp),
                    )
                    Text(
                        when {
                            txn.source == TxnSource.TRANSFER_LEG -> "self transfer"
                            txn.source == TxnSource.ADJUSTMENT -> "correction"
                            // Naming the person is the whole point: "not spending" on a
                            // 120 debit invites you to wonder what it was, when the app
                            // already knows it is money Arun owes you.
                            txn.owedBy != null -> "owed by ${txn.owedBy}"
                            else -> "not spending"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = money.muted,
                    )
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(start = 74.dp), color = MaterialTheme.colorScheme.outlineVariant)

    splitWith?.let { categoryId ->
        SplitSheet(
            state = state,
            anchor = txn,
            totalPaise = txn.amountPaise,
            initialCategoryId = categoryId,
            existingParts = listOf(txn),
            onApply = { parts ->
                vm.applySplit(txn, parts)
                splitWith = null
            },
            onDismiss = { splitWith = null },
        )
    }
}
