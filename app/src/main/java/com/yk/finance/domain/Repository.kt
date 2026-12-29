package com.yk.finance.domain

import com.yk.finance.backup.CsvExport
import com.yk.finance.data.Account
import com.yk.finance.data.AccountAlias
import com.yk.finance.data.AccountKind
import com.yk.finance.data.Category
import com.yk.finance.data.CategoryRule
import com.yk.finance.data.FinanceDao
import com.yk.finance.data.IgnoredAccount
import com.yk.finance.data.Sharing
import com.yk.finance.data.Txn
import com.yk.finance.data.TxnSource
import com.yk.finance.importer.AccountBinder
import com.yk.finance.importer.Committer
import com.yk.finance.importer.CsvImporter
import com.yk.finance.importer.DiffMatcher
import com.yk.finance.importer.DryRunResult
import com.yk.finance.importer.ImportOutcome
import com.yk.finance.parser.Channel
import com.yk.finance.parser.Direction
import com.yk.finance.parser.RuleBasedParser
import com.yk.finance.parser.applySpec
import com.yk.finance.parser.occurredAtFor
import com.yk.finance.parser.senderBankKey

/** Everything the UI can do to the ledger. */
class Repository(
    private val dao: FinanceDao,
    private val imports: ImportService,
    /** Null in tests that do not exercise learning. See [CategoryModel]. */
    private val model: CategoryModel? = null,
    private val outcomes: GuessOutcomes = GuessOutcomes.None,
    /**
     * Runs a change that touches several tables as one. Room's withTransaction in the app;
     * a plain call in tests, which have no database to roll back.
     */
    private val atomically: suspend (suspend () -> Unit) -> Unit = { it() },
) {

    /**
     * Used only to accept a tray entry a pattern already read, so that confirming one goes
     * through exactly the same pipeline a live message does - duplicates, transfers, ATM
     * legs and categorisation included. Built here rather than injected because it needs
     * nothing this class does not already hold, and it is stateless.
     */
    private val ingestor: SmsIngestor by lazy { SmsIngestor(dao, RuleBasedParser(), model) }

    val accounts = dao.observeAccounts()
    val recentTransactions = dao.observeRecent()
    val categories = dao.observeCategories()
    val reviews = dao.observeReviews()
    val reviewCount = dao.observeReviewCount()
    val budgets = dao.observeBudgets()
    val cycle = dao.observeCycleState()

    /** History-ranked chips for the quick-add sheet. */
    val quickAdd = dao.observeQuickAdd()

    /** How many rows are currently carrying a guess nobody has looked at. */
    val guessCount = dao.observeGuessCount()

    /** Spending the app declined to guess a category for. */
    val needsCategory = dao.observeNeedsCategory()

    // ----- export -----

    /**
     * The whole ledger as CSV. A readable report, not a backup: balances, budgets and
     * cycle state are not representable here. Snapshot is the thing that restores.
     */
    suspend fun ledgerCsv(): String = buildString {
        CsvExport.write(
            transactions = dao.allTransactions(),
            accounts = dao.allAccounts(),
            categories = dao.allCategories(),
            out = this,
        )
    }

    // ----- import -----

    /** Every import this ledger has ever taken, newest first. */
    val importBatches = dao.observeImportBatches()

    /**
     * Runs importer stages 1-6 against a file: reads it, compares the result with what
     * the app captured for itself, and works out exactly what a commit would do.
     *
     * Writes nothing. Stage 7 is the only code that writes, it lives in [ImportService],
     * and it is never reached from here - so this can be run against real exports as
     * often as you like. That is what makes the one-shot import rehearsable.
     *
     * The comparison window opens at the later of the cycle start and the first
     * transaction the app ever recorded. Measuring across days when the app was not
     * installed would report a capture failure that never happened.
     */
    suspend fun dryRun(
        fileName: String,
        text: String,
        cycleStart: Long,
        now: Long,
    ): DryRunResult {
        val plan = when (val outcome = CsvImporter.read(fileName, text)) {
            is ImportOutcome.Refused -> return DryRunResult.Refused(outcome.reason)
            is ImportOutcome.Ready -> outcome.plan
        }

        val accounts = dao.allAccounts()
        val ledger = dao.allTransactions()
        val ledgerStart = ledger.minOfOrNull { it.occurredAt } ?: now
        val windowStart = maxOf(cycleStart, ledgerStart)
        val bindingFor = { name: String -> AccountBinder.bindingFor(accounts, name) }

        val diff = DiffMatcher.diff(
            plan = plan,
            ledger = ledger,
            bindingFor = bindingFor,
            windowStart = windowStart,
            windowEnd = now,
        )

        val commit = Committer.plan(
            batchId = "import-" + now.toString(36) + "-" + kotlin.math.abs(fileName.hashCode()).toString(36),
            plan = plan,
            diff = diff,
            bindingFor = bindingFor,
            knownFingerprints = dao.allFingerprints().toSet(),
            knownCategories = dao.allCategories().map { it.name }.toSet(),
            canonicalCategory = CategorySync::canonical,
        )

        return DryRunResult.Ready(
            plan = plan,
            diff = diff,
            bindings = plan.accountNames.map { name ->
                DryRunResult.Binding(name, AccountBinder.accountFor(accounts, name))
            },
            commit = commit,
        )
    }

    /**
     * Import day. Writes the plan the rehearsal just showed, in one transaction.
     *
     * Takes the rehearsal's own [DryRunResult.Ready] rather than a file, so what is
     * written is exactly what was on screen when you agreed to it - there is no second
     * read of the file between the preview and the write.
     */
    suspend fun commitImport(ready: DryRunResult.Ready, now: Long): CommitResult =
        imports.commit(ready.commit, ready.diff, now)

    suspend fun undoImport(batchId: String): Boolean = imports.undo(batchId)

    suspend fun anchorBalance(batchId: String, accountId: Long, actualBalancePaise: Long, now: Long) =
        imports.anchorBalance(batchId, accountId, actualBalancePaise, now)

    suspend fun latestImport() = dao.latestImportBatch()

    /**
     * Teaches an account the name another app knows it by.
     *
     * The alias is removed from every other account first: a name that resolved to two
     * accounts would make the diff silently wrong rather than visibly incomplete.
     */
    suspend fun bindAlias(accountId: Long, alias: String) {
        val wanted = alias.trim()
        if (wanted.isEmpty()) return
        dao.allAccounts().forEach { account ->
            val existing = AccountBinder.aliasesOf(account)
            val keep = existing.filterNot { it.equals(wanted, ignoreCase = true) }
            val next = if (account.id == accountId) keep + wanted else keep
            if (next != existing) {
                dao.updateAccount(account.copy(aliases = next.joinToString("\n").ifEmpty { null }))
            }
        }
    }

    // ----- setup -----

    /** Setup wizard: plain-language accounts, no bank codes or digits required. */
    suspend fun createDeclaredAccount(name: String, openingBalancePaise: Long, isCash: Boolean) {
        // There is one Cash wallet, and (bank, accountToken) is unique, so a second one
        // is not a new account but a constraint failure that crashed the Accounts tab.
        // The wallet already there is the one meant; nothing to add.
        if (isCash && dao.cashAccount() != null) return
        dao.insertAccount(
            Account(
                displayName = name,
                bank = if (isCash) "CASH" else "UNBOUND",
                // Unbound accounts get a unique placeholder token; the real token is
                // attached when you bind the first SMS to this account.
                accountToken = if (isCash) "CASH" else "PENDING-${System.nanoTime()}",
                kind = if (isCash) AccountKind.CASH else AccountKind.BANK,
                openingBalancePaise = openingBalancePaise,
                currentBalancePaise = openingBalancePaise,
                providesBalance = false,
                needsConfirmation = false,
            ),
        )
    }

    /**
     * One-tap binding: the auto-created account seen in an SMS is folded into the
     * account you declared at setup. Its transactions and balance move across.
     *
     * The same thing as deleting the auto-created account and moving its history, so it
     * is exactly that. It used to be its own code, and two things it got wrong were fixed
     * there and not here: it overwrote the declared account's own bank identity when that
     * already had one, so that account's messages started creating a new entry; and it
     * added the auto account's balance onto the declared one even when the bank had
     * printed that balance, which double-counted the declared opening balance.
     */
    suspend fun bindAutoAccountTo(autoCreated: Account, declared: Account) =
        deleteAccount(autoCreated, moveToId = declared.id, stopTracking = false)

    suspend fun renameAccount(account: Account, name: String) {
        dao.updateAccount(account.copy(displayName = name, needsConfirmation = false))
    }

    // ----- deleting an account -----

    /** Accounts whose messages are switched off, for Settings to list and switch back on. */
    val ignoredAccounts = dao.observeIgnoredAccounts()

    /** Every extra set of digits an account answers to. */
    val accountAliases = dao.observeAliases()

    suspend fun unignoreAccount(bank: String, accountToken: String) =
        dao.unignoreAccount(bank, accountToken)

    /**
     * Deletes an account, either with its history or after moving that history elsewhere.
     * See [AccountRemoval] for what happens to the rows on either side.
     *
     * [stopTracking] switches off its bank messages, without which the next one creates
     * the account again. It is ignored when moving: the point of moving is that those
     * messages keep arriving, into the destination.
     *
     * All one transaction. Half a delete - rows gone but the account still there, or the
     * reverse - is a ledger that disagrees with itself.
     */
    suspend fun deleteAccount(account: Account, moveToId: Long?, stopTracking: Boolean) = atomically {
        // A destination that is gone, or that cannot take these rows, refuses the whole
        // thing. Falling through to the delete below would destroy the history the person
        // had asked to keep.
        val target = moveToId?.let { id ->
            dao.accountById(id)?.takeIf { AccountRemoval.canMoveInto(account, it) } ?: return@atomically
        }
        val own = dao.txnsForAccount(account.id)
        val related = relatedRows(own)

        if (target == null) {
            apply(AccountRemoval.deleteWithHistory(account.id, own, related))
            val identities = listOf(account.bank to account.accountToken) +
                dao.aliasesOf(account.id).map { it.bank to it.accountToken }
            dao.deleteAliasesOf(account.id)
            dao.deleteAccount(account.id)
            if (stopTracking && AccountRemoval.isMessageLinked(account)) {
                val now = System.currentTimeMillis()
                identities.forEach { (bank, token) ->
                    dao.ignoreAccount(IgnoredAccount(bank, token, account.displayName, now))
                }
            }
            return@atomically
        }

        val plan = AccountRemoval.moveTo(account.id, target.id, own, related)
        apply(plan)
        dao.repointAliases(fromAccountId = account.id, toAccountId = target.id)
        // Order is load-bearing. accounts has a UNIQUE index on (bank, accountToken),
        // so the old row must be gone before the destination can adopt its identity -
        // otherwise both rows hold the same pair and the update throws.
        dao.deleteAccount(account.id)

        val fresh = dao.accountById(target.id) ?: return@atomically
        val importNames = AccountRemoval.mergedImportNames(account, fresh, AccountBinder::aliasesOf)
        if (AccountRemoval.adoptsIdentity(account, fresh)) {
            dao.updateAccount(
                fresh.copy(
                    aliases = importNames,
                    bank = account.bank,
                    accountToken = account.accountToken,
                    // A balance the bank printed is the bank's own figure for this very
                    // account, and outranks any arithmetic. Otherwise the destination's
                    // opening balance stands and the moved rows are added to it.
                    currentBalancePaise = if (account.providesBalance) {
                        account.currentBalancePaise
                    } else {
                        fresh.currentBalancePaise + plan.balanceDeltaPaise
                    },
                    providesBalance = account.providesBalance,
                    needsConfirmation = false,
                ),
            )
        } else {
            if (AccountRemoval.isMessageLinked(account)) {
                // The destination keeps its own digits and answers to these as well,
                // or the next message about them would create the old account again.
                dao.upsertAlias(AccountAlias(account.bank, account.accountToken, fresh.id))
            }
            // Before the balance moves: this writes the whole row back, balance included.
            if (fresh.needsConfirmation || importNames != fresh.aliases) {
                dao.updateAccount(fresh.copy(needsConfirmation = false, aliases = importNames))
            }
            if (fresh.kind != AccountKind.CREDIT_CARD) dao.adjustBalance(fresh.id, plan.balanceDeltaPaise)
        }
    }

    /** Rows on other accounts tied to [own] by a transfer or a split. */
    private suspend fun relatedRows(own: List<Txn>): List<Txn> {
        val transfers = own.mapNotNull { it.transferGroupId }.distinct().flatMap { dao.transferLegs(it) }
        val splits = own.mapNotNull { it.splitGroupId }.distinct().flatMap { dao.splitGroup(it) }
        return (transfers + splits).distinctBy { it.id }
    }

    private suspend fun apply(plan: AccountRemoval.Plan) {
        if (plan.deleteIds.isNotEmpty()) dao.deleteTxns(plan.deleteIds)
        plan.updates.forEach { dao.updateTxn(it) }
    }

    // ----- manual cash -----

    /**
     * A hand-entered expense, on any account.
     *
     * Cash is the ordinary case - this, not the ATM withdrawal, is what counts as
     * spending, which is what stops cash being double-counted. Entering one against a
     * bank account is allowed but is the caller's judgement: the bank will usually SMS
     * the same payment, and nothing here can tell the two apart.
     */
    suspend fun addSpend(
        accountId: Long,
        amountPaise: Long,
        payee: String?,
        note: String?,
        categoryId: Long?,
        occurredAt: Long,
    ): Long {
        val id = dao.insertTxn(
            Txn(
                accountId = accountId,
                direction = Direction.DEBIT,
                amountPaise = amountPaise,
                occurredAt = occurredAt,
                payee = payee,
                reference = null,
                channel = Channel.UNKNOWN,
                categoryId = categoryId,
                countsAsSpending = true,
                source = TxnSource.MANUAL,
                note = note,
            ),
        )
        dao.adjustBalance(accountId, -amountPaise)
        return id
    }

    /** Removes a transaction and gives its money back. Undo for a mis-tapped chip. */
    suspend fun undoSpend(txnId: Long) {
        val txn = dao.txnById(txnId) ?: return
        dao.adjustBalance(
            txn.accountId,
            if (txn.direction == Direction.DEBIT) txn.amountPaise else -txn.amountPaise,
        )
        dao.deleteTxn(txn.id)
    }

    /** The default account for hand entry: cash, created on demand. */
    suspend fun ensureCashAccount(): Account {
        dao.cashAccount()?.let { return it }
        val created = Account(
            displayName = "Cash",
            bank = "CASH",
            accountToken = "CASH",
            kind = AccountKind.CASH,
        )
        return created.copy(id = dao.insertAccount(created))
    }

    suspend fun addCashSpend(
        amountPaise: Long,
        payee: String?,
        categoryId: Long?,
        occurredAt: Long,
        note: String? = null,
    ) {
        addSpend(ensureCashAccount().id, amountPaise, payee, note, categoryId, occurredAt)
    }

    fun unaccountedCash(cashAccountId: Long) = dao.observeUnaccountedCash(cashAccountId)

    // ----- categorisation -----

    /**
     * What one correction taught, so the interface can say it out loud and take it back.
     *
     * Learning used to be silent and permanent: you nudged a category while fixing a
     * note and changed what the app would do with that payee forever, with nothing on
     * screen to say so.
     */
    data class Learned(
        val payeeKey: String,
        val categoryId: Long,
        /** Rows the rule filed on your behalf. Not the row you tapped - you meant that one. */
        val backfilledIds: List<Long>,
        /**
         * The rows the back-fill filed, held whole rather than as ids.
         *
         * Undo clears their categories, so their examples have to come out of the
         * model with them - and the features are computed from the row, which by undo
         * time has already been rewritten in the database.
         *
         * The row you tapped is deliberately absent. Undo takes back the rule, not
         * your decision, so that row keeps its category and therefore keeps its place
         * in the model.
         */
        val backfilledRows: List<Txn> = emptyList(),
    )

    /**
     * One correction teaches the payee, and files rows that were never filed.
     *
     * The back-fill is bounded to rows with no category at all. Unbounded, it reached
     * through the whole ledger by raw payee text and overwrote decisions you had made
     * by hand - filing a shop as For Others in August, then tapping Food there in
     * September, silently rewrote August to Food and moved a total you had already read.
     *
     * Matching is on [Categorizer.payeeKey], the same normalised key the rule is stored
     * under. The old SQL matched the raw string, so the rule and its own back-fill
     * disagreed about which rows belonged to a payee.
     */
    suspend fun categorise(txn: Txn, categoryId: Long): Learned? {
        // A guess someone has looked at is no longer a guess, whichever way they
        // decided - and it is the looking, not the changing, that makes the row safe
        // to train on.
        if (txn.categoryWasInferred) {
            if (txn.categoryId == categoryId) outcomes.confirmed() else outcomes.corrected()
        }
        // A split part's spending flag follows its category: moving a part from a LENT
        // category to Food makes it spending again, and the reverse takes it out. Any
        // other row keeps the flag it has - a transfer leg or an adjustment is not
        // promoted into spending by being labelled.
        val countsAsSpending = if (txn.splitGroupId != null) {
            txn.direction == Direction.DEBIT && sharingLookup()(categoryId) != Sharing.LENT
        } else {
            txn.countsAsSpending
        }
        val decided = txn.copy(
            categoryId = categoryId,
            categoryWasInferred = false,
            countsAsSpending = countsAsSpending,
        )
        dao.updateTxn(decided)

        // The model has to end up believing exactly what the ledger says, so a change
        // of mind is a swap rather than an addition. A row that already carried a
        // category it did not guess is already an example, and learning the new one
        // without retiring the old would leave it asserting both.
        txn.categoryId?.takeIf { !txn.categoryWasInferred }?.let { model?.unlearn(txn, it) }

        // Taught regardless of whether a rule is possible. A Union row has no payee to
        // key a rule on, so correcting one used to teach nothing at all - and those are
        // the rows with the most to teach, because they are the ones the app cannot
        // otherwise guess.
        model?.learn(decided, categoryId)

        val key = Categorizer.payeeKey(txn.payee)
            ?: return Learned("", categoryId, emptyList())
        dao.upsertRule(CategoryRule(payeeKey = key, categoryId = categoryId, learned = true))

        val candidates = dao.uncategorisedWithPayee()
        val backfilled = Categorizer.backfillTargets(candidates, key, txn.id)
        if (backfilled.isEmpty()) return Learned(key, categoryId, backfilled)

        dao.setCategoryForIds(backfilled, categoryId)
        // Back-filled rows had no category, so they were not examples before and need
        // no retirement - only the new example each of them now is.
        val filled = candidates.filter { it.id in backfilled.toSet() }
        filled.forEach { model?.learn(it.copy(categoryId = categoryId), categoryId) }
        return Learned(key, categoryId, backfilled, backfilledRows = filled)
    }

    /**
     * Accepts a guess exactly as it stands.
     *
     * Not the same as calling [categorise] with the category already there: this is the
     * one-tap path through a list of guesses, and it deliberately writes no rule. The
     * model earned this row, so letting it also mint a permanent payee rule would turn
     * a glance into a commitment.
     */
    suspend fun confirmGuess(txn: Txn) {
        val categoryId = txn.categoryId ?: return
        if (!txn.categoryWasInferred) return
        dao.confirmGuess(txn.id)
        outcomes.confirmed()
        model?.learn(txn.copy(categoryWasInferred = false), categoryId)
    }

    /**
     * Takes back a rule and un-files exactly the rows it filed.
     *
     * The model follows the ledger here rather than the rule. Undo clears the
     * back-filled categories, so those examples go with them; it leaves the row you
     * tapped alone, so that example stays. Anything else and the model would start
     * disagreeing with the transactions it claims to be a projection of.
     */
    suspend fun undoLearned(learned: Learned) {
        learned.backfilledRows.forEach { model?.unlearn(it, learned.categoryId) }
        if (learned.payeeKey.isNotEmpty()) dao.deleteRuleByKey(learned.payeeKey)
        if (learned.backfilledIds.isNotEmpty()) dao.clearCategoryForIds(learned.backfilledIds)
    }

    // ----- v2.2: split bills -----

    /**
     * Writes a split, and returns the category it should teach the payee.
     *
     * Balance is deliberately untouched throughout. The bank took 320 once and said so
     * once; carving it into 200 and 120 afterwards moves no money, and an adjustBalance
     * anywhere in this path would invent some on every split.
     */
    suspend fun applySplit(anchor: Txn, parts: List<SplitPart>): Long? {
        val group = anchor.splitGroupId?.let { dao.splitGroup(it) } ?: listOf(anchor)
        val groupId = anchor.splitGroupId ?: java.util.UUID.randomUUID().toString()
        val sharing = sharingLookup()

        val plan = Splitter.plan(group, parts, groupId, sharing)
        plan.updates.forEach { dao.updateTxn(it) }
        plan.inserts.forEach { dao.insertTxn(it) }
        if (plan.deleteIds.isNotEmpty()) dao.deleteTxns(plan.deleteIds)

        return Splitter.learnTarget(parts, sharing)
    }

    /**
     * Records a new payment already divided.
     *
     * For cash, which sends no message and so can never be come back to: if the bill
     * cannot be split at the moment you key it in, it never will be. The full amount
     * is booked once - which is the single balance movement - and only then divided,
     * so the account moves by what you actually paid and by nothing else.
     */
    suspend fun addSplitSpend(
        accountId: Long,
        amountPaise: Long,
        payee: String?,
        note: String?,
        occurredAt: Long,
        parts: List<SplitPart>,
    ): Long? {
        val id = addSpend(accountId, amountPaise, payee, note, parts.firstOrNull()?.categoryId, occurredAt)
        val anchor = dao.txnById(id) ?: return null
        return applySplit(anchor, parts)
    }

    /** Teaches the payee from a split, if there was anything worth teaching. */
    suspend fun learnFromSplit(anchor: Txn, categoryId: Long): Learned? {
        val key = Categorizer.payeeKey(anchor.payee) ?: return null
        dao.upsertRule(CategoryRule(payeeKey = key, categoryId = categoryId, learned = true))
        return Learned(key, categoryId, emptyList())
    }

    /** Merges a split back into one row. Null when a repayment is still attached. */
    suspend fun unsplit(groupId: String): Boolean {
        val plan = Splitter.unsplit(dao.splitGroup(groupId)) ?: return false
        plan.updates.forEach { dao.updateTxn(it) }
        if (plan.deleteIds.isNotEmpty()) dao.deleteTxns(plan.deleteIds)
        return true
    }

    /**
     * Credits that could be somebody paying you back, newest first.
     *
     * Offered for you to pick from rather than matched automatically. A 120 refund from
     * a shop and a 120 repayment from Arun are the same number, and an app that guesses
     * between them is wrong in a way that is very hard to notice afterwards.
     */
    suspend fun settlementCandidates(limit: Int = 20): List<Txn> =
        dao.allCredits()
            .filter {
                it.splitGroupId == null &&
                    it.transferGroupId == null &&
                    it.source != TxnSource.TRANSFER_LEG &&
                    it.source != TxnSource.ADJUSTMENT
            }
            .sortedByDescending { it.occurredAt }
            .take(limit)

    /** Attaches an existing credit to the debt it clears. Balance already reflects it. */
    suspend fun settleWithCredit(groupId: String, creditId: Long) {
        val credit = dao.txnById(creditId) ?: return
        dao.updateTxn(credit.copy(splitGroupId = groupId, source = TxnSource.SETTLEMENT))
    }

    /** Cash handed back. Real money arriving, so this one does move the balance. */
    suspend fun settleWithCash(groupId: String, amountPaise: Long, occurredAt: Long, from: String?) {
        val cash = ensureCashAccount()
        dao.insertTxn(
            Txn(
                accountId = cash.id,
                direction = Direction.CREDIT,
                amountPaise = amountPaise,
                occurredAt = occurredAt,
                payee = from,
                reference = null,
                countsAsSpending = false,
                source = TxnSource.SETTLEMENT,
                splitGroupId = groupId,
                note = "Repaid",
            ),
        )
        dao.adjustBalance(cash.id, amountPaise)
    }

    /**
     * Detaches a repayment from the debt it was clearing.
     *
     * The row goes back to being an ordinary credit rather than being deleted - it is
     * money that genuinely arrived in an account, and deleting it would take a real
     * balance backwards to undo a piece of bookkeeping.
     */
    suspend fun unsettle(txnId: Long) {
        val txn = dao.txnById(txnId) ?: return
        val restored = if (txn.rawMessage != null) TxnSource.SMS else TxnSource.MANUAL
        dao.updateTxn(txn.copy(splitGroupId = null, source = restored))
    }

    /**
     * Accepts that a debt is not coming back.
     *
     * Converted where it stands, on the day it happened, rather than booked as a fresh
     * expense today - the money left your account that afternoon and it was always that
     * month's spending. You only found out later. The month's total moves, which is why
     * the interface states the figure before doing it.
     */
    suspend fun writeOff(txnId: Long, givenCategoryId: Long) {
        val txn = dao.txnById(txnId) ?: return
        dao.updateTxn(
            txn.copy(
                categoryId = givenCategoryId,
                countsAsSpending = true,
                owedBy = null,
            ),
        )
    }

    private suspend fun sharingLookup(): (Long?) -> Sharing {
        val byId = dao.allCategories().associateBy { it.id }
        return { id -> id?.let { byId[it]?.sharing } ?: Sharing.NONE }
    }

    // ----- reconcile (ICICI and any bank that sends no Avl Bal) -----

    /**
     * Books the gap between computed and real balance as a visible ADJUSTMENT row
     * rather than quietly rewriting the number. The size of these adjustments is the
     * honest measure of how much the parser is missing.
     */
    suspend fun reconcile(account: Account, actualBalancePaise: Long, now: Long) {
        val delta = actualBalancePaise - account.currentBalancePaise
        if (delta != 0L) {
            dao.insertTxn(
                Txn(
                    accountId = account.id,
                    direction = if (delta < 0) Direction.DEBIT else Direction.CREDIT,
                    amountPaise = kotlin.math.abs(delta),
                    occurredAt = now,
                    payee = "Balance correction",
                    reference = null,
                    countsAsSpending = false,
                    source = TxnSource.ADJUSTMENT,
                    note = "Reconciled to actual balance",
                ),
            )
        }
        dao.setBalance(account.id, actualBalancePaise)
        dao.updateAccount(account.copy(lastReconciledAt = now, currentBalancePaise = actualBalancePaise))
    }

    /** True when a non-self-healing account has not been confirmed this cycle. */
    suspend fun needsReconcilePrompt(account: Account): Boolean {
        if (account.providesBalance || account.kind == AccountKind.CASH) return false
        return (account.lastReconciledAt ?: 0L) < CycleBackfill.currentStart(dao, System.currentTimeMillis())
    }

    // ----- salary tagging -----

    /** Teaches the cycle anchor from a credit you identify as salary. */
    suspend fun markAsSalary(txn: Txn) {
        val account = dao.accountById(txn.accountId) ?: return
        val now = System.currentTimeMillis()
        val state = dao.cycleState() ?: CycleCalculator.seed(now)
        dao.upsertCycle(
            state.copy(
                salaryBank = account.bank,
                salaryPayee = txn.payee,
                salaryAmountPaise = txn.amountPaise,
            ),
        )
        // Tagging an old salary teaches the app what salary looks like. It does not move you
        // back into that old cycle, which is what this used to do.
        CycleBackfill.sync(dao, now, mayGoBack = true)
    }

    /** Every cycle is worked out again from the new payday; nothing in the ledger changes. */
    suspend fun setPaydayDay(day: Int) {
        val now = System.currentTimeMillis()
        dao.upsertCycle((dao.cycleState() ?: CycleCalculator.seed(now, day)).copy(paydayDay = day))
        CycleBackfill.sync(dao, now, mayGoBack = true)
    }

    /** Drops what the app wrote down about an auto pay. Its payments stay in the ledger. */
    suspend fun forgetAutoPay(merchant: String) = dao.deleteAutoPays(
        dao.allAutoPays().filter { AutoPays.sameMerchant(it.merchant, merchant) }.map { it.id },
    )

    // ----- budgets & review tray -----

    /**
     * Writes a limit, either standing or pinned to one cycle.
     *
     * [thisCycleOnly] is the difference between "Food is 4,500 from now on" and "Food
     * is 5,000 in September because of the wedding" - the second must not silently
     * become the first, which is the whole reason Budget carries a periodStart.
     */
    suspend fun setBudget(
        categoryId: Long?,
        limitPaise: Long,
        periodStart: Long,
        thisCycleOnly: Boolean,
    ) {
        dao.upsertBudget(
            BudgetResolver.rowToWrite(
                budgets = dao.allBudgets(),
                categoryId = categoryId,
                limitPaise = limitPaise,
                periodStart = periodStart,
                thisCycleOnly = thisCycleOnly,
            ),
        )
    }

    suspend fun deleteBudget(id: Long) = dao.deleteBudget(id)

    suspend fun dismissReview(id: Long) = dao.dismissReview(id)

    /** Accept a tray entry a pattern read, and trust that pattern from now on. */
    suspend fun confirmReview(reviewId: Long) {
        val review = dao.reviewById(reviewId) ?: return
        ingestor.confirmAndIngest(review)
        ingestor.fileQueued()
    }

    /**
     * Rescues a message the parser could not read, as a hand-entered transaction, and
     * learns its sentence so the bank's next message of the same shape files itself.
     *
     * Dated by the message, not by the tap. See occurredAtFor.
     *
     * One transaction, so that a second tap on Record finds the tray entry already gone
     * rather than filing the same payment twice.
     */
    suspend fun recordFromReview(
        reviewId: Long,
        accountId: Long,
        amountPaise: Long,
        direction: Direction,
        payee: String?,
        categoryId: Long?,
    ) {
        atomically {
            val review = dao.reviewById(reviewId) ?: return@atomically
            val account = dao.accountById(accountId) ?: return@atomically

            // Filed under the bank that sent it, which is who its next message will come
            // from. The account's own bank is "UNBOUND" for one added by hand, and a template
            // filed under that would never be tried against anything.
            val bank = senderBankKey(review.sender, review.rawMessage) ?: account.bank
            val learned = TemplateLearner.learn(
                rawMessage = review.rawMessage,
                amountPaise = amountPaise,
                direction = direction,
                account = account,
                payee = payee,
                bank = bank,
            )
            learned?.let { dao.insertLearnedPattern(it) }
            learned?.accountToken?.let { linkAccount(account, bank, it) }

            // Taught under the name you typed and under the one the bank printed, because
            // the next message will carry the printed one: "Aone Traders" typed over
            // "AONE TRA" taught a rule no future message would ever look up.
            if (categoryId != null) {
                val printed = learned?.let { applySpec(it.toPatternSpec(), review.rawMessage, review.receivedAt)?.payee }
                listOfNotNull(payee, printed)
                    .mapNotNull(Categorizer::payeeKey)
                    .distinct()
                    .forEach { dao.upsertRule(CategoryRule(payeeKey = it, categoryId = categoryId)) }
            }

            val occurred = occurredAtFor(review.rawMessage, review.receivedAt)
            dao.insertTxn(
                Txn(
                    accountId = accountId,
                    direction = direction,
                    amountPaise = amountPaise,
                    occurredAt = occurred.millis,
                    payee = payee,
                    reference = null,
                    categoryId = categoryId,
                    countsAsSpending = direction == Direction.DEBIT,
                    source = TxnSource.MANUAL,
                    rawMessage = review.rawMessage,
                    timeWasInferred = occurred.timeWasInferred,
                ),
            )
            dao.adjustBalance(accountId, if (direction == Direction.DEBIT) -amountPaise else amountPaise)
            dao.dismissReview(reviewId)
        }
        ingestor.fileQueued()
    }

    /**
     * Ties the digits a message printed to the account you filed it against, so that bank's
     * next message lands there by itself instead of creating an account of its own.
     *
     * Only where it cannot be a slip of the finger. An account you added by hand, which no
     * message has claimed yet, takes these digits as its own; an account at the same bank
     * answers to them as well (a debit card and the account it draws on print different
     * digits). Filing a Union message against Cash, or against an ICICI account, records
     * that one message and links nothing - one wrong tap would otherwise send every future
     * Union message to the wrong place without a word. Digits something else already
     * answers to are left alone for the same reason.
     */
    private suspend fun linkAccount(account: Account, bank: String, token: String) {
        if (dao.findAccount(bank, token) != null || dao.aliasFor(bank, token) != null) return
        when {
            AccountRemoval.isUnbound(account) ->
                dao.updateAccount(account.copy(bank = bank, accountToken = token, needsConfirmation = false))
            account.bank.equals(bank, ignoreCase = true) ->
                dao.upsertAlias(AccountAlias(bank, token, account.id))
        }
    }

    // ----- v2.0: editing what is already recorded -----

    /**
     * Rewrites a transaction and repairs both balances.
     *
     * The old effect is reversed before the new one is applied, and the account may
     * change, so this is two adjustments rather than a delta - moving a 500 expense
     * from Card to Cash has to give Card its money back and take it from Cash.
     *
     * SMS-sourced rows keep their rawMessage and reference whatever is edited: the
     * message the bank actually sent is evidence, and nothing on the edit screen is
     * allowed to erase it.
     */
    suspend fun updateTransaction(
        id: Long,
        accountId: Long,
        direction: Direction,
        amountPaise: Long,
        occurredAt: Long,
        payee: String?,
        note: String?,
        categoryId: Long?,
    ): Boolean {
        val existing = dao.txnById(id) ?: return false
        // A split part's *amount* is the group's business, never one row's. Let this
        // through and the group stops summing to what the bank took - 200 + 150 against
        // a 320 debit - while every part still looks like a perfectly ordinary
        // transaction, so nothing on screen would ever show the disagreement. Narrowed
        // to the amount rather than the whole row, because fixing a note or a date on
        // one part breaks nothing.
        if (existing.splitGroupId != null && amountPaise != existing.amountPaise) return false
        // A transfer leg's amount is fixed: editing one leg independently would desync
        // the pair and drift account balances.
        val isTransferLeg = existing.transferGroupId != null || existing.source == TxnSource.TRANSFER_LEG
        if (isTransferLeg && amountPaise != existing.amountPaise) return false
        // So are its direction and account. The edit screen used to send DEBIT for any
        // row that was not income, so saving a note on the *credit* leg of a transfer
        // rewrote it as a debit: the reversal below gave back -amount, the re-apply took
        // -amount again, and the receiving account ended 2x the transfer short. Both
        // fields belong to the pair, so an edit to one leg cannot touch them.
        val newDirection = if (isTransferLeg) existing.direction else direction
        val newAccountId = if (isTransferLeg) existing.accountId else accountId
        dao.adjustBalance(
            existing.accountId,
            if (existing.direction == Direction.DEBIT) existing.amountPaise else -existing.amountPaise,
        )
        val countsAsSpending = when {
            // A transfer leg or a correction stays what it is; editing its note must
            // not promote it into spending and double-count money that never moved.
            isTransferLeg -> false
            existing.source == TxnSource.ADJUSTMENT -> false
            // A part of a split bill filed as money someone owes you is carried as a
            // debt, not as spending (see Splitter). Reading the flag off the direction
            // alone turned a LENT part back into expenditure the moment its note was
            // fixed, and moved a month's total by money that was never yours to spend.
            existing.splitGroupId != null ->
                newDirection == Direction.DEBIT && sharingLookup()(categoryId) != Sharing.LENT
            else -> newDirection == Direction.DEBIT
        }
        dao.updateTxn(
            existing.copy(
                accountId = newAccountId,
                direction = newDirection,
                amountPaise = amountPaise,
                occurredAt = occurredAt,
                payee = payee,
                note = note,
                categoryId = categoryId,
                countsAsSpending = countsAsSpending,
            ),
        )
        dao.adjustBalance(newAccountId, if (newDirection == Direction.DEBIT) -amountPaise else amountPaise)
        return true
    }

    /**
     * Teaches a payee from an edit, reporting it so the interface can offer Undo.
     *
     * Was fired inside updateTransaction with no return value and no notice, so changing
     * a category while fixing a note rewrote what the app would do with that payee
     * forever and said nothing.
     */
    suspend fun learnFromEdit(payee: String?, categoryId: Long): Learned? {
        val key = Categorizer.payeeKey(payee) ?: return null
        dao.upsertRule(CategoryRule(payeeKey = key, categoryId = categoryId, learned = true))
        return Learned(key, categoryId, emptyList())
    }

    /** Deletes a transaction and gives its money back. Both legs go if it is a transfer. */
    suspend fun deleteTransaction(id: Long) {
        val txn = dao.txnById(id) ?: return
        val group = txn.transferGroupId
        val rows = if (group != null) dao.transferLegs(group) else listOf(txn)
        rows.forEach { row ->
            dao.adjustBalance(
                row.accountId,
                if (row.direction == Direction.DEBIT) row.amountPaise else -row.amountPaise,
            )
            dao.deleteTxn(row.id)
        }
    }

    /** Hand-entered income. The mirror of addSpend, and never counted as spending. */
    suspend fun addIncome(
        accountId: Long,
        amountPaise: Long,
        payee: String?,
        note: String?,
        categoryId: Long?,
        occurredAt: Long,
    ): Long {
        val id = dao.insertTxn(
            Txn(
                accountId = accountId,
                direction = Direction.CREDIT,
                amountPaise = amountPaise,
                occurredAt = occurredAt,
                payee = payee,
                reference = null,
                channel = Channel.UNKNOWN,
                categoryId = categoryId,
                countsAsSpending = false,
                source = TxnSource.MANUAL,
                note = note,
            ),
        )
        dao.adjustBalance(accountId, amountPaise)
        return id
    }

    /**
     * Money moved between your own accounts: two legs sharing a group id, neither
     * counted as spending. This is the same shape the SMS path produces for an ATM
     * withdrawal, so a transfer entered by hand and one detected from a message are
     * indistinguishable downstream - which is what stops either being read as an expense.
     */
    suspend fun addTransfer(
        fromAccountId: Long,
        toAccountId: Long,
        amountPaise: Long,
        note: String?,
        occurredAt: Long,
    ): Long {
        val groupId = "manual-" + occurredAt.toString(36) + "-" + System.nanoTime().toString(36)
        val out = dao.insertTxn(
            Txn(
                accountId = fromAccountId,
                direction = Direction.DEBIT,
                amountPaise = amountPaise,
                occurredAt = occurredAt,
                payee = "Transfer",
                reference = null,
                countsAsSpending = false,
                transferGroupId = groupId,
                source = TxnSource.TRANSFER_LEG,
                note = note,
            ),
        )
        dao.insertTxn(
            Txn(
                accountId = toAccountId,
                direction = Direction.CREDIT,
                amountPaise = amountPaise,
                occurredAt = occurredAt,
                payee = "Transfer",
                reference = null,
                countsAsSpending = false,
                transferGroupId = groupId,
                source = TxnSource.TRANSFER_LEG,
                note = note,
            ),
        )
        dao.adjustBalance(fromAccountId, -amountPaise)
        dao.adjustBalance(toAccountId, amountPaise)
        return out
    }

    // ----- v2.0: categories, their looks, and the rules that feed them -----

    val rules = dao.observeRules()

    suspend fun createCategory(name: String, isIncome: Boolean): Long {
        val wanted = CategorySync.canonical(name.trim())
        if (wanted.isEmpty()) return -1
        dao.categoryByName(wanted)?.let { return it.id }
        return dao.insertCategoryReturningId(
            Category(
                name = wanted,
                isIncome = isIncome,
                iconKey = Looks.categoryIcon(wanted),
                colourHex = Looks.categoryColour(wanted),
            ),
        )
    }

    suspend fun updateCategory(category: Category, name: String, iconKey: String, colourHex: String) {
        // A rename onto a name another category already holds is refused rather than
        // written: two "Food" rows look like one on every screen, and CategorySync
        // would re-seed the vacated name on the next launch, so the rename could never
        // actually stick. The look still changes; only the clashing name is kept as it was.
        val typed = name.trim()
        val taken = typed.isNotEmpty() &&
            !typed.equals(category.name, ignoreCase = true) &&
            dao.categoryByName(typed)?.let { it.id != category.id } == true
        val wanted = if (typed.isEmpty() || taken) category.name else typed
        dao.updateCategory(category.copy(name = wanted, iconKey = iconKey, colourHex = colourHex))
    }

    /**
     * Deletes a category, moving everything that points at it somewhere else first.
     *
     * A destination is required rather than optional: transactions left holding a
     * deleted id read on screen as spending that lost its label for no reason, and the
     * learned rules would keep filing new spending into a category that is gone.
     */
    suspend fun deleteCategory(category: Category, moveToId: Long) {
        if (category.id == moveToId) return
        dao.moveTransactionsToCategory(category.id, moveToId)
        dao.moveRulesToCategory(category.id, moveToId)
        if (dao.allBudgets().any { it.categoryId == moveToId }) {
            dao.deleteBudgetsForCategory(category.id)
        } else {
            dao.moveBudgetsToCategory(category.id, moveToId)
        }
        dao.deleteCategory(category.id)
    }

    /** Forgets one learned payee mapping. The transactions it already filed stay put. */
    suspend fun deleteRule(id: Long) = dao.deleteRule(id)

    suspend fun updateAccountLook(account: Account, name: String, iconKey: String, colourHex: String) {
        dao.updateAccount(
            account.copy(
                displayName = name.trim().ifEmpty { account.displayName },
                iconKey = iconKey,
                colourHex = colourHex,
                needsConfirmation = false,
            ),
        )
    }

    // ----- v2.0: periods -----

    val boundaries = dao.observeBoundaries()
    val autoPays = dao.observeAutoPays()

    val allTransactions = dao.observeAllTransactions()
}
