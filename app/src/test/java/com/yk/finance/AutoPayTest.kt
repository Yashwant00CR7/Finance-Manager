package com.yk.finance

import com.yk.finance.data.AutoPay
import com.yk.finance.data.Txn
import com.yk.finance.domain.AutoPayAlert
import com.yk.finance.domain.AutoPays
import com.yk.finance.domain.IngestOutcome
import com.yk.finance.domain.SmsIngestor
import com.yk.finance.parser.AutoPayNotice.Kind
import com.yk.finance.parser.Channel
import com.yk.finance.parser.Direction
import com.yk.finance.parser.RuleBasedParser
import com.yk.finance.parser.detectChannel
import com.yk.finance.parser.readAutoPayNotice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Noticing an auto pay when it is set up, and following every payment after that. */
class AutoPayTest {

    private val now = 1_798_300_000_000L
    private val day = 86_400_000L
    private val dao = InMemoryDao()
    private val ingestor = SmsIngestor(dao, RuleBasedParser())

    private val iciciPaid = "Your account has been debited with Rs 649.00 towards Netflix Entertainment Ser for AutoPay " +
        "MERCHANTMANDATE. RRN 421723106963. Avl Bal Rs 10,000.00-ICICI Bank"
    private val created = "Your UPI-Mandate for Rs 199.00 is successfully created towards Netflix Entertainment " +
        "Services India LLP from A/c No: **5401. UMN:meera.p@ybl. If not you, kindly report on 22122911997."

    // ---------- reading the set-up message ----------

    @Test
    fun `known set-up messages are read in full`() {
        val upi = readAutoPayNotice(created)!!
        assertEquals(Kind.SET_UP, upi.kind)
        assertEquals("Netflix Entertainment Services India LLP", upi.merchant)
        assertEquals(199_00L, upi.limitPaise)
        assertEquals("5401", upi.accountToken)
        assertEquals("meera.p@ybl", upi.reference)
        assertFalse(upi.isGuess)

        val card = readAutoPayNotice(
            "Dear Customer, we have activated Standing Instructions on your ICICI Bank Credit Card 8502. Merchant: Amazon, " +
                "Maximum Amount: INR 5000.00, Frequency: annual, Start Date: 07/01/2026, End Date: 07/01/2031, Mandate ID: " +
                "YESiillfCD. To manage your Standing Instructions, visit www.icicibank.com",
        )!!
        assertEquals("Amazon", card.merchant)
        assertEquals(5_000_00L, card.limitPaise)
        assertEquals("annual", card.frequency)
        assertEquals("YESiillfCD", card.reference)

        val federal = readAutoPayNotice(
            "Dear Customer, You have successfully created a mandate on SAAVN for a ASPRESENTED frequency starting from " +
                "01-07-2024 for a maximum amount of Rs 89.00 Mandate Ref No- a2577ebd@pingpay - Federal Bank",
        )!!
        assertEquals("SAAVN", federal.merchant)
        assertEquals(89_00L, federal.limitPaise)
        assertNull(federal.frequency)
    }

    @Test
    fun `a cancellation is read as one`() {
        val n = readAutoPayNotice("UPI AutoPay for OpenAI from slice a/c XX5106 for Rs. 1,999 is revoked. UMN - shop.kirana@slc - slice")!!
        assertEquals(Kind.ENDED, n.kind)
        assertEquals("OpenAI", n.merchant)
    }

    /** Invented wordings: no real ICICI or Union sample was found, which is why these are guesses. */
    @Test
    fun `an unfamiliar set-up wording is kept but marked as a guess`() {
        listOf(
            "Dear Customer, UPI AutoPay mandate for Rs.499.00 towards Spotify India has been successfully registered on your A/c XX742-ICICI Bank",
            "Your UPI AutoPay for Spotify India is set up for Rs 499.00 from A/c *2209 -Union Bank of India",
        ).forEach { body ->
            val n = readAutoPayNotice(body)!!
            assertEquals(body, "Spotify India", n.merchant)
            assertEquals(499_00L, n.limitPaise)
            assertEquals(Kind.SET_UP, n.kind)
            assertTrue(n.isGuess)
        }
    }

    @Test
    fun `messages about auto pay that set nothing up are not notices`() {
        listOf(
            iciciPaid,
            "Your account will be debited with Rs 649.00 on 03-Oct-25 towards Netflix Entertainment Ser for AutoPay MERCHANTMANDATE, RRN 836628135344-ICICI Bank.",
            "sonyliv has sent you an AutoPay request for up to Rs. 1499. Click to approve this request now: https://phone.pe/x",
            "OTP 963610 for UPI Autopay mandate. Do not share. -CUB",
            "Hi, payment of INR 199.00 via e-mandate declined for ID: NX789XYZABC on Federal Bank Debit Card 2918.",
            "Dear Customer, Your mandate with ref no- a7915@pingpay registered against SWIGGY for Rs 2.00 successfully executed on 01-07-2024 21:41:07.",
            "For the upcoming UPI AutoPay Mandate set for 01-11-2026 05:30:00 , your account will be debited with Rs.229.00 towards Google Play",
            "Auto Pay HDFC Bank NACH Mandate : Rs. 100000.00 UMRN:HDFC64 To:NationalSecuritiesClearin Freq ADHO received today for processing.",
            "Your A/c XX742 is debited for Rs 200 towards SWIGGY",
        ).forEach { assertNull(it, readAutoPayNotice(it)) }
    }

    // ---------- payments ----------

    @Test
    fun `a debit under a mandate is an auto pay, a dividend by ACH is not`() {
        assertEquals(Channel.AUTOPAY, detectChannel(iciciPaid, Direction.DEBIT))
        assertEquals(Channel.AUTOPAY, detectChannel("ICICI Bank Acc XX1 debited Rs. 5 on 10-Nov-26 InfoNACH*EDELWEISS.Avl", Direction.DEBIT))
        assertEquals(Channel.UNKNOWN, detectChannel("ICICI Bank Account XX843 credited:Rs. 104.00. Info ACH*VARUNBEVERAGES", Direction.CREDIT))
        assertEquals(Channel.UPI, detectChannel("debited for Rs 5; SHOP credited. UPI:123456789", Direction.DEBIT))
    }

    @Test
    fun `an ICICI auto pay asks once, then books itself against the only ICICI account`() = runBlocking {
        val icici = dao.bank("ICICI Savings", "ICICI")
        dao.bank("Union Savings", "UNION")

        assertTrue(ingestor.ingest("AX-ICICIT-S", iciciPaid, now) is IngestOutcome.AwaitingConfirmation)
        assertTrue("nothing is booked before you agree", dao.txns.isEmpty())
        ingestor.confirmAndIngest(dao.allReviews().single())

        val second = iciciPaid.replace("421723106963", "421723109999").replace("10,000.00", "9,351.00")
        assertTrue(ingestor.ingest("AX-ICICIT-S", second, now + 30 * day) is IngestOutcome.Recorded)

        assertEquals(2, dao.txns.size)
        dao.txns.values.forEach {
            assertEquals(icici.id, it.accountId)
            assertEquals(Channel.AUTOPAY, it.channel)
            assertEquals("Netflix Entertainment Ser", it.payee)
        }
        val after = dao.accountById(icici.id)!!
        assertEquals(9_351_00L, after.currentBalancePaise)
        assertFalse("ordinary ICICI alerts still carry no balance", after.providesBalance)
        assertEquals("no phantom account", 2, dao.accounts.size)
    }

    @Test
    fun `with two ICICI accounts the app asks rather than picking one`() = runBlocking {
        dao.bank("ICICI Savings", "ICICI", "742")
        dao.bank("ICICI Joint", "ICICI", "150")
        assertEquals(IngestOutcome.Queued, ingestor.ingest("AX-ICICIT-S", iciciPaid, now))
        val review = dao.allReviews().single()
        assertTrue(ingestor.confirmAndIngest(review) is IngestOutcome.Ignored)
        assertEquals("the message is still there", 1, dao.allReviews().size)
        assertTrue(dao.txns.isEmpty())
    }

    // ---------- the list ----------

    @Test
    fun `a set-up is written down once and moves no money`() = runBlocking {
        val first = ingestor.ingest("VM-HDFCBK", created, now) as IngestOutcome.AutoPayChanged
        ingestor.ingest("VM-HDFCBK", created, now + 1000)
        assertEquals(1, dao.autoPays.size)
        assertTrue(dao.txns.isEmpty() && dao.allReviews().isEmpty())
        assertEquals("Auto pay set up: Netflix Entertainment Services India LLP", AutoPayAlert.compose(first.autoPay).title)
    }

    @Test
    fun `an unknown sender cannot add an auto pay`() = runBlocking {
        ingestor.ingest("+919812345678", created, now)
        ingestor.ingest("VM-SHOPPY", created.replace("Bank", ""), now)
        assertTrue(dao.autoPays.isEmpty())
    }

    @Test
    fun `cancelling closes the one that was set up`() = runBlocking {
        val setUp = "Your UPI AutoPay for Spotify India is set up for Rs 499.00 from A/c *2209 -Union Bank of India"
        val cancelled = "Your UPI AutoPay for Spotify India from A/c *2209 has been cancelled -Union Bank of India"
        ingestor.ingest("VM-UNIONB", setUp, now)
        ingestor.ingest("VM-UNIONB", cancelled, now + 5 * day)
        val row = dao.autoPays.values.single()
        assertEquals(now, row.setUpAt)
        assertEquals(now + 5 * day, row.endedAt)
    }

    private var nextId = 100L
    private fun debit(payee: String?, paise: Long, at: Long, channel: Channel = Channel.UPI) = Txn(
        id = nextId++, accountId = 1, direction = Direction.DEBIT, amountPaise = paise, occurredAt = at,
        payee = payee, reference = null, channel = channel, countsAsSpending = true,
    )

    private val netflix = AutoPay(
        id = 1, merchant = "Netflix Entertainment Services India LLP", bank = "ICICI",
        limitPaise = 649_00, setUpAt = now, rawMessage = "",
    )

    @Test
    fun `payments are followed from the set-up on, even under a shortened name`() {
        val list = AutoPays.summarise(
            listOf(netflix),
            listOf(
                debit("Netflix Entertainment Ser", 649_00, now + 30 * day, Channel.AUTOPAY),
                // Union names the merchant and never says auto pay.
                debit("NETFLIX ENTERTAINMENT SERVICES", 649_00, now + 60 * day),
                debit("NETFLIX ENTERTAINMENT SERVICES", 649_00, now - 60 * day),
                debit("NETFLIX ENTERTAINMENT SERVICES", 5_000_00, now + 61 * day),
                debit("SWIGGY", 100_00, now + 62 * day),
            ),
        )
        val only = list.single()
        assertEquals(2, only.payments.size)
        assertEquals(1, only.matchedByName)
        assertEquals(1_298_00L, only.totalPaise)
    }

    @Test
    fun `an auto pay agreed before the app was installed shows from its payments`() {
        val list = AutoPays.summarise(
            emptyList(),
            listOf(
                debit("BAJAJ FINSERV EMI", 4_500_00, now, Channel.AUTOPAY),
                debit("BAJAJ FINSERV EMI", 4_500_00, now + 30 * day, Channel.AUTOPAY),
                debit("SWIGGY", 100_00, now),
            ),
        )
        assertNull(list.single().setUp)
        assertEquals(9_000_00L, list.single().totalPaise)
    }
}
