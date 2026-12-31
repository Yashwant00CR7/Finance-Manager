package com.yk.finance

import com.yk.finance.data.PendingReview
import com.yk.finance.data.TxnSource
import com.yk.finance.data.Txn
import com.yk.finance.domain.CatchUp
import com.yk.finance.domain.CatchUp.Companion.DAY
import com.yk.finance.domain.CatchUp.Companion.MINUTE
import com.yk.finance.domain.CatchUpState
import com.yk.finance.domain.InboxSms
import com.yk.finance.domain.InboxSource
import com.yk.finance.domain.IngestOutcome
import com.yk.finance.domain.MessageGate
import com.yk.finance.domain.SmsIngestor
import com.yk.finance.parser.Direction
import com.yk.finance.parser.ParseResult
import com.yk.finance.parser.RuleBasedParser
import com.yk.finance.parser.Tier
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every way a bank message was found to go missing for good, starting from the three the
 * owner's phone showed on 31 December 2026: one test per way.
 */
class MissedMessagesTest {

    private val dao = InMemoryDao()
    private val ingestor = SmsIngestor(dao, RuleBasedParser())
    private val gate = MessageGate(dao, ingestor)
    private val state = object : CatchUpState {
        override var lastScanAt: Long? = null
        override var backfilled = false
    }
    private val catchUp = CatchUp(dao, gate, state)

    private val sender = "JD-UNIONB-S"
    private val credit = "A/c *4242 Credited for Rs:6000.00 on 21-12-2026 09:14:59 by Mob Bk ref no 111111111110 " +
        "Avl Bal Rs:20000.32.Never Share OTP/PIN/CVV-Union Bank of India"
    private val debit = "Union Bank of India A/c*4242 Dr Rs250.00 on 29-12-26 21:25 by MB 123456789012 Fv.SAMPLE, " +
        "Bal Rs12345.67 Not U?Call 18002333/SMS BLOCK 4242 to 0000000000"
    private val wrongPin = "Dear Customer,Please enter correct Login PIN for Union-Ease app. You have 2 more " +
        "attempt/s remaining.-Union Bank of India"

    private val creditAt = 1_797_824_700_000L // 21 Dec 2026, 09:15 IST
    private val debitAt = 1_798_559_700_000L // 29 Dec 2026, 21:25 IST
    private val now = 1_798_746_600_000L // 1 Jan 2027, 01:20 IST

    private fun sms(body: String, at: Long, from: String = sender) = InboxSms(from, body, at - 2_000, at)

    private class Inbox(val messages: List<InboxSms>) : InboxSource {
        override suspend fun messagesSince(fromMillis: Long) =
            messages.filter { it.receivedAt > fromMillis }.sortedBy { it.receivedAt }
    }

    private suspend fun union() = dao.findAccount("UNION", "4242")!!

    // ----- reading the messages -----

    @Test
    fun `the short Union debit is read in full and books itself`() = runTest {
        val sms = (RuleBasedParser().parse(sender, debit, debitAt) as ParseResult.Parsed).sms
        assertEquals(Tier.VERIFIED, sms.tier)
        assertEquals(Direction.DEBIT, sms.direction)
        assertEquals(250_00L, sms.amountPaise)
        assertEquals("4242", sms.accountToken)
        assertEquals("SAMPLE", sms.payee)
        assertEquals("123456789012", sms.reference)
        assertEquals(12_345_67L, sms.availableBalancePaise)
        assertEquals(debitAt, sms.occurredAt)
        assertTrue(ingestor.ingest(sender, debit, debitAt) is IngestOutcome.Recorded)
    }

    @Test
    fun `the three messages in the screenshot give two payments and nothing else`() = runTest {
        val report = catchUp.run(
            Inbox(listOf(sms(credit, creditAt), sms(wrongPin, debitAt - DAY), sms(debit, debitAt))), now,
        )
        assertEquals(2, report.recorded)
        assertEquals(1, report.ignored)
        assertEquals(0, dao.reviews.size)
        assertEquals(12_345_67L, union().currentBalancePaise)
    }

    // ----- finding them -----

    @Test
    fun `an older gap is found even though a newer message was filed live`() = runTest {
        gate.ingestOnce(sms(debit, debitAt), checkLedger = false)
        val report = catchUp.run(Inbox(listOf(sms(credit, creditAt), sms(debit, debitAt))), now)
        assertEquals(1, report.recorded)
        assertEquals(2, dao.txns.size)
    }

    @Test
    fun `a phone already scanned by the old version still gets one full look back`() = runTest {
        state.lastScanAt = now - DAY
        assertEquals(1, catchUp.run(Inbox(listOf(sms(credit, creditAt))), now).recorded)
        assertTrue(state.backfilled)
    }

    @Test
    fun `an inbox that cannot be read is not mistaken for an empty one`() = runTest {
        state.lastScanAt = creditAt - MINUTE
        val failure = runCatching { catchUp.run({ error("provider busy") }, now) }
        assertTrue(failure.isFailure)
        assertEquals(creditAt - MINUTE, state.lastScanAt)
        assertEquals(1, catchUp.run(Inbox(listOf(sms(credit, creditAt))), now).recorded)
    }

    @Test
    fun `a message the phone wrote to the inbox late is still found`() = runTest {
        catchUp.run(Inbox(emptyList()), debitAt + 6 * 60 * MINUTE)
        assertEquals(1, catchUp.run(Inbox(listOf(sms(debit, debitAt))), now).recorded)
    }

    @Test
    fun `a message nothing could read is tried again after the app learns more`() = runTest {
        val deaf = MessageGate(dao, SmsIngestor(dao, RuleBasedParser(emptyList(), emptyList(), emptyList())))
        val unread = sms(debit, debitAt, from = "+919876543210")
        assertTrue(deaf.ingestOnce(unread, checkLedger = false) is IngestOutcome.Ignored)
        assertTrue("an ignored message must not be marked as dealt with", dao.seen.isEmpty())
    }

    @Test
    fun `the claim and the filing are one step so being killed between them loses nothing`() = runTest {
        var wrapped = 0
        val safe = MessageGate(dao, ingestor) { block -> wrapped++; block() }
        assertNotNull(safe.ingestOnce(sms(debit, debitAt), checkLedger = false))
        assertEquals(1, wrapped)
    }

    // ----- not breaking anything while recovering -----

    @Test
    fun `recovering an old message leaves the newer bank balance alone`() = runTest {
        gate.ingestOnce(sms(debit, debitAt), checkLedger = false)
        catchUp.run(Inbox(listOf(sms(credit, creditAt))), now)
        assertEquals(12_345_67L, union().currentBalancePaise)
    }

    @Test
    fun `an old bank balance is brought forward by what was entered by hand since`() = runTest {
        ingestor.ingest(sender, credit, creditAt)
        val account = union()
        dao.insertTxn(byHand(account.id, 100_00, creditAt + 2 * DAY))
        val earlier = credit.replace("21-12-2026", "22-12-2026").replace("111111111110", "111111111111")
            .replace("20000.32", "26000.32")
        ingestor.ingest(sender, earlier, creditAt + DAY)
        assertEquals(25_900_32L, union().currentBalancePaise)
    }

    @Test
    fun `a balance you corrected yourself is not moved by an older payment`() = runTest {
        val icici = dao.bank("ICICI", "ICICI", "888", balance = 5_000_00)
        dao.updateAccount(icici.copy(lastReconciledAt = debitAt))
        val body = "ICICI Bank Acct XX888 debited for Rs 125.00 on 21-Dec-26; SAMPLE SHOP credited. UPI:555555555555."
        assertTrue(ingestor.ingest("AD-ICICIB", body, creditAt) is IngestOutcome.Recorded)
        assertEquals(5_000_00L, dao.accountById(icici.id)!!.currentBalancePaise)
    }

    @Test
    fun `a payment you already typed in is asked about rather than counted twice`() = runTest {
        gate.ingestOnce(sms(credit, creditAt), checkLedger = false)
        dao.insertTxn(byHand(union().id, 250_00, debitAt + 60 * MINUTE))
        state.backfilled = false

        val report = catchUp.run(Inbox(listOf(sms(debit, debitAt))), now)

        assertEquals(1, report.needReview)
        assertEquals(2, dao.txns.size)
        assertEquals("the next start must not file it behind your back", 0, ingestor.fileQueued())
        assertEquals(1, dao.reviews.size)

        assertTrue(ingestor.confirmAndIngest(dao.reviews.values.single()) is IngestOutcome.Recorded)
        assertEquals(3, dao.txns.size)
    }

    @Test
    fun `a payment typed in while its message waited in the tray stays there`() = runTest {
        ingestor.ingest(sender, credit, creditAt)
        dao.insertTxn(byHand(union().id, 250_00, debitAt))
        dao.insertReview(PendingReview(sender = sender, rawMessage = debit, receivedAt = debitAt, reason = "please confirm"))
        assertEquals(0, ingestor.fileQueued())
        assertEquals(1, dao.reviews.size)
    }

    @Test
    fun `a payment you deleted does not come back by itself`() = runTest {
        catchUp.run(Inbox(listOf(sms(debit, debitAt))), debitAt + MINUTE)
        dao.repository().deleteTransaction(dao.txns.values.single().id)
        assertEquals(1, catchUp.run(Inbox(listOf(sms(debit, debitAt))), debitAt + DAY).alreadySeen)
        assertTrue(dao.txns.isEmpty())
    }

    // ----- looking again on request -----

    @Test
    fun `looking again offers a message that was seen but is nowhere in the records`() = runTest {
        catchUp.run(Inbox(listOf(sms(debit, debitAt))), now)
        dao.repository().deleteTransaction(dao.txns.values.single().id)

        val report = catchUp.run(Inbox(listOf(sms(debit, debitAt))), now + MINUTE, thorough = true)

        assertEquals(1, report.needReview)
        assertTrue("offered, never booked", dao.txns.isEmpty())
        assertEquals(0, ingestor.fileQueued())
    }

    @Test
    fun `looking again reaches past the first look and leaves filed payments alone`() = runTest {
        val old = sms(debit.replace("29-12-26", "20-11-26"), debitAt - 39 * DAY)
        val inbox = Inbox(listOf(old, sms(credit, creditAt), sms(debit, debitAt)))
        assertEquals(2, catchUp.run(inbox, now).recorded)
        assertEquals(0, catchUp.run(inbox, now + 1).recovered)

        assertEquals(1, catchUp.run(inbox, now + 2, thorough = true).recorded)
        assertEquals(0, catchUp.run(inbox, now + 3, thorough = true).recovered)
        assertEquals(3, dao.txns.size)
    }

    @Test
    fun `looking again does not offer the second alert for a payment already filed`() = runTest {
        val twin = "A/c *4242 Debited for Rs:250.00 on 29-12-2026 21:25:10 by Mob Bk ref no 123456789012 " +
            "Avl Bal Rs:12345.67.Never Share OTP/PIN/CVV-Union Bank of India"
        val inbox = Inbox(listOf(sms(debit, debitAt), sms(twin, debitAt + 10_000)))
        assertEquals(1, catchUp.run(inbox, now).duplicates)
        assertEquals(0, catchUp.run(inbox, now + 1, thorough = true).recovered)
    }

    // ----- dropped without a word -----

    @Test
    fun `a payment that also mentions something still to come reaches the tray`() {
        val body = "Rs 500.00 debited from A/c XX4242 on 29-12-26 for NEFT. The payee will be credited within 2 hours."
        assertTrue(RuleBasedParser().parse(sender, body, debitAt) !is ParseResult.Ignored)
    }

    @Test
    fun `a payment that has only been announced is still ignored`() {
        listOf(
            "Rs 500.00 will be debited from your A/c XX4242 on 05-01-27 for Netflix mandate.",
            "Your A/c XX4242 is to be debited with Rs 500.00 on 05-01-27.",
        ).forEach { assertTrue(it, RuleBasedParser().parse(sender, it, debitAt) is ParseResult.Ignored) }
    }

    private fun byHand(accountId: Long, paise: Long, at: Long) = Txn(
        accountId = accountId, direction = Direction.DEBIT, amountPaise = paise, occurredAt = at,
        payee = "Jagad", reference = null, countsAsSpending = true, source = TxnSource.MANUAL,
    )
}
