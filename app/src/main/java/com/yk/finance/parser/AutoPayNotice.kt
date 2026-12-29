package com.yk.finance.parser

/** A bank saying that an auto pay now exists, or no longer does. No money has moved. */
data class AutoPayNotice(
    val kind: Kind,
    val merchant: String,
    /** The most one payment may be. Null when the message does not say. */
    val limitPaise: Long?,
    val frequency: String? = null,
    val accountToken: String? = null,
    val reference: String? = null,
    /**
     * Read from the general wording rather than from a sentence with a known sample.
     * Shown as unconfirmed, the same contract every other guess in the app keeps.
     */
    val isGuess: Boolean = false,
) {
    enum class Kind { SET_UP, ENDED }
}

private fun ci(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)

private const val AMT = """(?<amount>[0-9][0-9,]*(?:\.\d{1,2})?)"""
private const val TOKEN = """[Xx*]*(?<acct>\d{3,})"""

private class Shape(
    val kind: AutoPayNotice.Kind,
    val regex: Regex,
) {
    val names = declaredGroupNames(regex.pattern)
}

/** Each has a verbatim sample in docs/bank-sms-formats.md, "Auto pay notices". */
private val KNOWN = listOf(
    // HDFC and SBI: "Your UPI-Mandate for Rs 199.00 is successfully created towards Netflix
    // Entertainment Services India LLP from A/c No: **5401. UMN:..."
    Shape(
        AutoPayNotice.Kind.SET_UP,
        ci("""UPI-?\s?Mandate\s+for\s+$CURRENCY\s*$AMT\s+is\s+successfully\s+created\s+towards\s+(?<merchant>.+?)\s+from\s+A/c\s+No:?\s*$TOKEN(?:\.\s*UMN\s*[:-]\s*(?<ref>[^\s,]+?)(?:\.\s|\s|$))?"""),
    ),
    // Federal: "You have successfully created a mandate on SAAVN for a ASPRESENTED frequency
    // starting from 01-07-2024 for a maximum amount of Rs 89.00 Mandate Ref No- ...@pingpay"
    Shape(
        AutoPayNotice.Kind.SET_UP,
        ci("""successfully\s+created\s+a\s+mandate\s+on\s+(?<merchant>.+?)\s+for\s+an?\s+(?<freq>\w+)\s+frequency\b.*?maximum\s+amount\s+of\s+$CURRENCY\s*$AMT(?:\s+Mandate\s+Ref\s+No-?\s*(?<ref>\S+))?"""),
    ),
    // ICICI credit card: "we have activated Standing Instructions on your ICICI Bank Credit
    // Card 8502. Merchant: Amazon, Maximum Amount: INR 5000.00, Frequency: annual, ..."
    Shape(
        AutoPayNotice.Kind.SET_UP,
        ci("""activated\s+Standing\s+Instructions?\s+on\s+your\s+.{0,40}?Card\s+$TOKEN\.\s*Merchant:\s*(?<merchant>[^,]+?)\s*,\s*Maximum\s+Amount:\s*$CURRENCY\s*$AMT(?:,\s*Frequency:\s*(?<freq>[^,]+))?(?:.*?Mandate\s+ID:\s*(?<ref>\w+))?"""),
    ),
    // slice: "UPI AutoPay for OpenAI from slice a/c XX5106 for Rs. 1,999 is revoked. UMN - ..."
    Shape(
        AutoPayNotice.Kind.ENDED,
        ci("""UPI\s+AutoPay\s+for\s+(?<merchant>.+?)\s+from\s+.{0,30}?a/c\s+$TOKEN\s+for\s+$CURRENCY\s*$AMT\s+is\s+revoked(?:\.\s*UMN\s*[:-]\s*(?<ref>\S+))?"""),
    ),
)

// ----- the general wording, for banks with no known sample -----
//
// Neither ICICI nor Union has a published sample of the message they send when an auto pay is
// set up on a savings account. Every money pattern in this app waits for one; this can go
// ahead of it, because a wrong answer here puts an unconfirmed line in a list and never
// touches a balance or a total.

private val NAMES_AUTO_PAY = ci("""auto[\s-]?pay|mandate|standing\s+instruction""")
private val WAS_SET_UP = ci("""\b(?:created|registered|set\s?up|activated|approved|authori[sz]ed)\b""")
private val WAS_ENDED = ci("""\b(?:is|has\s+been|was|been|successfully)\s+(?:successfully\s+)?(?:revoked|cancell?ed|deactivated)\b""")

/**
 * What makes a message that uses those words something else: a request nobody has approved,
 * a payment under an existing mandate, a reminder, a failure, or a one-time block for a
 * share application.
 */
private val NOT_A_NOTICE = ci(
    """\brequest|\bOTP\b|one[\s-]?time|\bIPO\b|\bASBA\b|\bblocked\b|declin|fail|reject|pending|expire|paused|execut|process|debited|deducted|upcoming|\bdue\b|scheduled|not\s+(?:been\s+)?(?:created|registered|set|activated|approved)|to\s+(?:set\s?up|activate|create|register|approve|authori[sz]e)|will\s+be""",
)

private const val MERCHANT = """(?<merchant>[A-Za-z][A-Za-z0-9 .&'*_/-]{1,60}?)"""
private const val MERCHANT_END = """(?=\s+(?:from|for|on|with|via|upto|up\s+to|is|has|was|of|frequency|starting|using|UMN|Ref)\b|\s*[,;(\n]|\.(?:\s|$)|\s*-\s|$)"""

private val LOOSE_MERCHANT = listOf(
    ci("""\btowards\s+$MERCHANT$MERCHANT_END"""),
    ci("""\bMerchant\s*:\s*$MERCHANT$MERCHANT_END"""),
    ci("""\bin\s+favou?r\s+of\s+$MERCHANT$MERCHANT_END"""),
    ci("""(?:auto[\s-]?pay|mandate|instructions?)\s+(?:for|to|with|on)\s+$MERCHANT$MERCHANT_END"""),
    ci("""\b(?:for|to|with)\s+$MERCHANT$MERCHANT_END"""),
)
private val NOT_A_MERCHANT = ci("""^(?:Rs|INR|a|an|the|your|you|us|A/c|account|bank|max(?:imum)?|amount|UPI|auto\s?pay)\b""")
private val LOOSE_AMOUNT = ci("""$CURRENCY\s*$AMT""")

/**
 * Reads an auto pay being set up or cancelled, or null when the message is neither.
 *
 * Runs before the transaction parser, which rejects all of these by design: a mandate names
 * a ceiling, and booking it would invent money that was never spent.
 */
fun readAutoPayNotice(body: String): AutoPayNotice? {
    // The message can wrap, and "." does not cross a line.
    val text = body.replace(Regex("""\s+"""), " ").trim()

    KNOWN.forEach { shape ->
        val m = shape.regex.find(text) ?: return@forEach
        val groups = m.groups as? MatchNamedGroupCollection ?: return@forEach
        fun group(name: String) =
            if (name in shape.names) groups[name]?.value?.trim()?.trimEnd('.')?.takeIf { it.isNotBlank() } else null
        return AutoPayNotice(
            kind = shape.kind,
            merchant = group("merchant") ?: return@forEach,
            limitPaise = group("amount")?.let(::parseAmountToPaise),
            // "ASPRESENTED" is the UPI term for whenever the merchant asks.
            frequency = group("freq")?.lowercase()?.takeUnless { it == "aspresented" },
            accountToken = group("acct"),
            reference = group("ref"),
        )
    }

    if (!NAMES_AUTO_PAY.containsMatchIn(text) || NOT_A_NOTICE.containsMatchIn(text)) return null
    val kind = when {
        WAS_ENDED.containsMatchIn(text) -> AutoPayNotice.Kind.ENDED
        WAS_SET_UP.containsMatchIn(text) -> AutoPayNotice.Kind.SET_UP
        else -> return null
    }
    val merchant = LOOSE_MERCHANT.firstNotNullOfOrNull { pattern ->
        pattern.findAll(text)
            .mapNotNull { (it.groups as? MatchNamedGroupCollection)?.get("merchant")?.value?.trim() }
            .firstOrNull { !NOT_A_MERCHANT.containsMatchIn(it) }
    } ?: return null
    return AutoPayNotice(
        kind = kind,
        merchant = merchant,
        limitPaise = LOOSE_AMOUNT.find(text)
            ?.let { (it.groups as? MatchNamedGroupCollection)?.get("amount")?.value }
            ?.let(::parseAmountToPaise),
        accountToken = accountTokensIn(text).firstOrNull(),
        isGuess = true,
    )
}

/**
 * The bank behind a notice, or null when the sender is nobody we can name.
 *
 * Stricter than [senderBankKey], which lets an unknown header stand for its own bank: PhonePe's
 * "has sent you an AutoPay request" and a merchant's marketing both talk about auto pay.
 */
fun autoPayNoticeBank(sender: String, body: String): String? {
    if (senderBankKey(sender, body) == null) return null
    return bankForSender(sender) ?: bankMentionedIn(body)
}
