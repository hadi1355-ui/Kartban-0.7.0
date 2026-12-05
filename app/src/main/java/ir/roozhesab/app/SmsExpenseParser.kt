package ir.roozhesab.app

import java.security.MessageDigest
import java.util.Locale
import com.ibm.icu.util.PersianCalendar

/** Parses bank debit alerts. Any explicitly signed negative amount is retained for user review,
 * including transfer-labelled messages such as Bank Melli's "انتقال:511,000-" format. */
object SmsExpenseParser {
    data class PersianDateParts(
        val year: Int?, val month: Int, val day: Int,
        val hour: Int = 0, val minute: Int = 0, val second: Int = 0
    )
    data class Candidate(
        val amount: Long,
        val timestamp: Long,
        val fingerprint: String,
        val persianDate: PersianDateParts? = null,
        val bankName: String = ""
    )

    private val amountToken = Regex("(?<![0-9])([0-9][0-9,٬،]{2,})")
    private val leadingNegative = Regex("(?<![0-9])[-−﹣－]\\s*([0-9][0-9,٬، ]*[0-9]|[0-9]{4,})(?![0-9])")
    private val trailingNegative = Regex("(?<![0-9])([0-9][0-9,٬، ]*[0-9]|[0-9]{4,})\\s*[-−﹣－](?![0-9])")
    private val datePattern = Regex("(?<![0-9])(?:(\\d{2}|\\d{4})/)?(\\d{1,2})/(\\d{1,2})(?:[-_ T\\r\\n]+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?")
    private val bankMarker = "10.6461472.1"
    private val debitWord = Regex("برداشت|خرید|پرداخت قبض|پرداخت قسط|کارمزد")
    private val otpWords = listOf("رمز پویا", "رمز یکبار مصرف", "کد تایید", "کد تأیید", "رمز:", "رمز :")

    fun normalizeDigits(s: String): String = buildString {
        s.forEach { ch -> append(when (ch) {
            in '۰'..'۹' -> (ch.code - '۰'.code + '0'.code).toChar()
            in '٠'..'٩' -> (ch.code - '٠'.code + '0'.code).toChar()
            '٬', '،' -> ','
            '−', '﹣', '－' -> '-'
            '\u00a0', '\u202f' -> ' '
            else -> ch
        }) }
    }

    /** Kept for compatibility with earlier parser tests; transfer wording alone is not a debit. */
    fun isTransferNotice(body: String): Long? {
        val text = normalizeDigits(body)
        if (!Regex("انتقال\\s+به|کارت\\s+به\\s+کارت").containsMatchIn(text)) return null
        return text.lineSequence().mapNotNull { line ->
            val clean = line.trim().replace(" ", "")
            if (clean.matches(Regex("[0-9]{1,3}(?:,[0-9]{3})+"))) clean.replace(",", "").toLongOrNull() else null
        }.firstOrNull()
    }

    fun parseDebit(
        sender: String?, body: String, timestamp: Long,
        knownBankSenders: Set<String> = emptySet(),
        bankMappings: Map<String, String> = emptyMap(),
        excludedSenders: Set<String> = emptySet()
    ): Candidate? {
        val text = normalizeDigits(body).replace('\u200c', ' ')
        if (otpWords.any { text.contains(it, ignoreCase = true) }) return null

        val senderValue = sender?.trim().orEmpty()
        val normalizedSender = normalizeSender(senderValue)
        if (excludedSenders.any { normalizeSender(it) == normalizedSender }) return null
        val configuredBankName = bankMappings.entries.firstOrNull { normalizeSender(it.key) == normalizedSender }?.value?.takeIf { it.isNotBlank() }
        val suggestedBankName = knownSenderBankNames[normalizedSender]
        val senderIsKnown = senderValue in knownBankSenders || configuredBankName != null || suggestedBankName != null
        val signedNegative = findSignedNegativeAmount(text)
        val bankContext = senderIsKnown || text.contains(bankMarker) ||
            text.contains("مانده") || text.contains("حساب:") || text.contains("حساب :") ||
            text.contains("بانک") || text.contains("بانك") || text.contains("انتقال") ||
            text.contains("برداشت") || text.contains("خرید")
        // A signed negative amount is intentionally retained even if the message says انتقال.
        // The user decides whether that transfer is an expense and can delete it. Positive
        // amounts still require a bank context and an explicit debit/purchase phrase.
        val parsedAmount = signedNegative ?: (if (bankContext) findExplicitPositiveDebitAmount(text) else null) ?: return null
        if (parsedAmount <= 0) return null

        val persianDate = parsePersianDate(text)
        // Keep the same fingerprint recipe used by 0.5.7 so a rescan matches existing records
        // and cannot replace user-edited descriptions/categories.
        val raw = "$sender|$timestamp|$parsedAmount|${text.hashCode()}"
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
        val bankName = configuredBankName ?: suggestedBankName ?: detectBankName(text)
        return Candidate(parsedAmount, timestamp, hash, persianDate, bankName)
    }

    private fun findSignedNegativeAmount(text: String): Long? {
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isBlank() || trimmed.contains("مانده")) continue
            // Bank Melli uses compact date/time like 0908-22:39; it is not a negative amount.
            if (Regex("^\\d{4}-\\d{1,2}:\\d{2}(?::\\d{2})?$").matches(trimmed)) continue
            val match = leadingNegative.find(trimmed) ?: trailingNegative.find(trimmed) ?: continue
            val rawDigits = match.groupValues[1].filter { it in '0'..'9' }
            if (rawDigits.length < 4) continue
            rawDigits.toLongOrNull()?.let { if (it > 0) return it }
        }
        return null
    }

    private fun findExplicitPositiveDebitAmount(text: String): Long? {
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.contains("مانده")) continue
            // Some banks (including Parsian) send a successful-payment notice rather than
            // the usual debit wording. Accept only the explicit bank-notice construction;
            // do not treat generic "پرداخت مبلغ ..." messages as expenses.
            val successfulPaymentNotice = Regex("پرداخت\\s+شما.*?به\\s+مبلغ")
            val keyword = debitWord.find(trimmed) ?: successfulPaymentNotice.find(trimmed) ?: continue
            val afterKeyword = trimmed.substring(keyword.range.last + 1)
            val raw = amountToken.find(afterKeyword)?.groupValues?.get(1) ?: continue
            raw.replace(",", "").replace(" ", "").toLongOrNull()?.let { if (it > 0) return it }
        }
        return null
    }


    private fun normalizeSender(value: String): String = normalizeDigits(value).filter { it.isLetterOrDigit() }.lowercase(Locale.ROOT)

    // Commonly published sender IDs. Banks may change IDs by mobile operator or service;
    // user-defined Settings mappings always take precedence over this suggestion list.
    private val knownSenderBankNames = mapOf(
        "20000" to "بانک سامان",
        "200020" to "بانک سپه", "200021" to "بانک سپه", "200022" to "بانک سپه",
        "200030" to "بانک ملت", "200033" to "بانک ملت",
        "200038" to "بانک سینا", "200050" to "بانک اقتصاد نوین",
        "200060" to "بانک صادرات", "200070" to "بانک تجارت", "20007010" to "بانک تجارت",
        "2000911" to "بانک کشاورزی",
        "300014" to "بانک مسکن", "300017" to "بانک ملی ایران", "30009417" to "بانک ملی ایران",
        "300044" to "بانک رفاه", "300066" to "بانک رفاه",
        "300054" to "بانک پارسیان", "300055" to "بانک پارسیان", "30007" to "بانک پارسیان",
        "100088" to "بانک سرمایه", "1000900" to "بانک پاسارگاد", "50009000" to "بانک پاسارگاد",
        "1000700" to "بانک توسعه تعاون", "100070007" to "بانک توسعه تعاون"
    )

    private fun detectBankName(text: String): String {
        val normalized = text.replace('ك', 'ک').replace('ي', 'ی')
        val banks = listOf(
            "ملی" to "بانک ملی ایران", "سامان" to "بانک سامان", "ملت" to "بانک ملت",
            "صادرات" to "بانک صادرات", "تجارت" to "بانک تجارت", "سپه" to "بانک سپه",
            "کشاورزی" to "بانک کشاورزی", "پاسارگاد" to "بانک پاسارگاد", "پارسیان" to "بانک پارسیان",
            "اقتصاد نوین" to "بانک اقتصاد نوین", "مسکن" to "بانک مسکن", "رفاه" to "بانک رفاه",
            "رسالت" to "بانک قرض‌الحسنه رسالت", "سینا" to "بانک سینا", "سرمایه" to "بانک سرمایه",
            "شهر" to "بانک شهر", "ایران زمین" to "بانک ایران‌زمین", "پست بانک" to "پست بانک ایران"
        )
        return banks.firstOrNull { (needle, _) -> normalized.contains(needle) }?.second.orEmpty()
    }

    private fun parsePersianDate(text: String): PersianDateParts? {
        val match = datePattern.find(text) ?: return null
        val rawYear = match.groupValues[1].takeIf { it.isNotBlank() }?.toIntOrNull()
        val year = rawYear?.let { if (it < 100) 1400 + it else it }
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val day = match.groupValues[3].toIntOrNull() ?: return null
        val hour = match.groupValues[4].takeIf { it.isNotBlank() }?.toIntOrNull() ?: 0
        val minute = match.groupValues[5].takeIf { it.isNotBlank() }?.toIntOrNull() ?: 0
        val second = match.groupValues[6].takeIf { it.isNotBlank() }?.toIntOrNull() ?: 0
        if (month !in 1..12 || day !in 1..31 ||
            hour !in 0..23 || minute !in 0..59 || second !in 0..59
        ) return null

        // Validate against the actual Persian calendar (including Esfand leap years).
        // A missing year uses the SMS receipt year only for validation; the returned
        // date keeps year=null so the caller can apply its existing fallback behavior.
        val validationYear = year ?: PersianCalendar().get(PersianCalendar.YEAR)
        val validDate = runCatching {
            PersianCalendar().apply {
                isLenient = false
                clear()
                set(PersianCalendar.YEAR, validationYear)
                set(PersianCalendar.MONTH, month - 1)
                set(PersianCalendar.DAY_OF_MONTH, day)
                set(PersianCalendar.HOUR_OF_DAY, hour)
                set(PersianCalendar.MINUTE, minute)
                set(PersianCalendar.SECOND, second)
                timeInMillis // Force strict calendar validation.
            }
        }.isSuccess
        if (!validDate) return null

        return PersianDateParts(year, month, day, hour, minute, second)
    }
}
