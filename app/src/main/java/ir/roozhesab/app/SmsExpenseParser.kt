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
    enum class DateConfidence { EXPLICIT_FULL_DATE, INFERRED_YEAR, INFERRED_MONTH, RECEIPT_TIMESTAMP }

    data class Candidate(
        val amount: Long,
        val timestamp: Long,
        val fingerprint: String,
        val persianDate: PersianDateParts? = null,
        val bankName: String = "",
        val dateConfidence: DateConfidence = DateConfidence.RECEIPT_TIMESTAMP
    )

    private data class DateResolution(
        val parts: PersianDateParts? = null,
        val confidence: DateConfidence = DateConfidence.RECEIPT_TIMESTAMP,
        val invalid: Boolean = false
    )

    private val amountToken = Regex("(?<![0-9])([0-9][0-9,٬،]{2,})")
    private val leadingNegative = Regex("(?<![0-9])[-−﹣－]\\s*([0-9][0-9,٬، ]*[0-9]|[0-9]{4,})(?![0-9])")
    private val trailingNegative = Regex("(?<![0-9])([0-9][0-9,٬، ]*[0-9]|[0-9]{4,})\\s*[-−﹣－](?![0-9])")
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

        val dateResolution = resolvePersianDate(text, timestamp)
        // A date-shaped but impossible/ambiguous date must not silently fall back to the
        // SMS receipt date: doing so would create a financially misleading transaction.
        if (dateResolution.invalid) return null
        val persianDate = dateResolution.parts
        // Keep the same fingerprint recipe used by 0.5.7 so a rescan matches existing records
        // and cannot replace user-edited descriptions/categories.
        val raw = "$sender|$timestamp|$parsedAmount|${text.hashCode()}"
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
        val bankName = configuredBankName ?: suggestedBankName ?: detectBankName(text)
        return Candidate(parsedAmount, timestamp, hash, persianDate, bankName, dateResolution.confidence)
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

    /**
     * Resolves incomplete bank dates against the SMS provider's receipt timestamp.
     * The receipt timestamp is the anchor; the phone's current date is deliberately not used.
     *
     * Supported examples:
     *  - 1405/09/13-19:49 (complete Persian date)
     *  - 05/09/13-19:49 (two-digit Persian year)
     *  - 09/13-19:49 (month/day; infer year)
     *  - 0908-22:39 (compact month/day used by some bank messages)
     *  - 13-19:49 or a standalone 13 (infer month/year only when close to receipt)
     *  - 19:49 (use receipt date, retain explicit transaction time)
     */
    private fun resolvePersianDate(text: String, receivedAt: Long): DateResolution {
        val received = PersianCalendar().apply { timeInMillis = receivedAt }
        val receivedYear = received.get(PersianCalendar.YEAR)
        val receivedMonth = received.get(PersianCalendar.MONTH) + 1
        val receivedDay = received.get(PersianCalendar.DAY_OF_MONTH)
        val receivedHour = received.get(PersianCalendar.HOUR_OF_DAY)
        val receivedMinute = received.get(PersianCalendar.MINUTE)
        val receivedSecond = received.get(PersianCalendar.SECOND)

        val slashOrDashDate = Regex("(?<![0-9])(?:(\\d{2}|\\d{4})[/-])?(\\d{1,2})/(\\d{1,2})(?:[-_ T\\r\\n]+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?(?![0-9])")
        val compactMonthDay = Regex("(?<![0-9])(\\d{2})(\\d{2})[-_ ]+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?![0-9])")
        val dayWithTime = Regex("(?<![0-9])(?:روز\\s*)?(\\d{1,2})[-_ ]+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?![0-9])")
        val timeOnly = Regex("(?<![0-9])(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?![0-9])")

        fun intGroup(m: MatchResult, index: Int, default: Int = 0): Int = m.groupValues[index].takeIf { it.isNotBlank() }?.toIntOrNull() ?: default
        fun validTime(h: Int, min: Int, sec: Int): Boolean = h in 0..23 && min in 0..59 && sec in 0..59
        fun validPersianDate(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long? {
            if (year !in 1300..1500 || month !in 1..12 || day !in 1..31 || !validTime(hour, minute, second)) return null
            return runCatching {
                PersianCalendar().apply {
                    isLenient = false
                    clear()
                    set(PersianCalendar.YEAR, year)
                    set(PersianCalendar.MONTH, month - 1)
                    set(PersianCalendar.DAY_OF_MONTH, day)
                    set(PersianCalendar.HOUR_OF_DAY, hour)
                    set(PersianCalendar.MINUTE, minute)
                    set(PersianCalendar.SECOND, second)
                    set(PersianCalendar.MILLISECOND, 0)
                }.timeInMillis
            }.getOrNull()
        }
        fun partsFromMillis(millis: Long): PersianDateParts {
            val c = PersianCalendar().apply { timeInMillis = millis }
            return PersianDateParts(c.get(PersianCalendar.YEAR), c.get(PersianCalendar.MONTH) + 1,
                c.get(PersianCalendar.DAY_OF_MONTH), c.get(PersianCalendar.HOUR_OF_DAY),
                c.get(PersianCalendar.MINUTE), c.get(PersianCalendar.SECOND))
        }

        // Full or partial slash date. Search the whole message, but require date separators
        // so account/card numbers cannot be mistaken for dates.
        val dateMatch = slashOrDashDate.find(text)
        if (dateMatch != null) {
            val rawYear = dateMatch.groupValues[1].takeIf { it.isNotBlank() }?.toIntOrNull()
            val month = intGroup(dateMatch, 2, -1)
            val day = intGroup(dateMatch, 3, -1)
            val hour = intGroup(dateMatch, 4)
            val minute = intGroup(dateMatch, 5)
            val second = intGroup(dateMatch, 6)
            if (month !in 1..12 || day !in 1..31 || !validTime(hour, minute, second)) return DateResolution(invalid = true)

            val normalizedYear = when {
                rawYear == null -> null
                rawYear < 100 -> 1400 + rawYear
                rawYear in 1900..2200 -> {
                    // A four-digit Gregorian year is converted to the Persian calendar.
                    val gregorian = runCatching {
                        java.util.GregorianCalendar().apply {
                            isLenient = false; clear(); set(rawYear, month - 1, day, hour, minute, second)
                            set(java.util.Calendar.MILLISECOND, 0)
                        }.timeInMillis
                    }.getOrNull() ?: return DateResolution(invalid = true)
                    val converted = partsFromMillis(gregorian)
                    val ms = validPersianDate(converted.year ?: return DateResolution(invalid = true), converted.month,
                        converted.day, converted.hour, converted.minute, converted.second)
                        ?: return DateResolution(invalid = true)
                    return DateResolution(partsFromMillis(ms), DateConfidence.EXPLICIT_FULL_DATE)
                }
                else -> rawYear
            }
            if (normalizedYear != null) {
                val millis = validPersianDate(normalizedYear, month, day, hour, minute, second)
                    ?: return DateResolution(invalid = true)
                return DateResolution(partsFromMillis(millis), DateConfidence.EXPLICIT_FULL_DATE)
            }

            // Missing year: compare this and adjacent Persian years to the SMS receipt time.
            // Never select a date materially after receipt; allow a small delivery/clock tolerance.
            val tolerance = 6L * 60L * 60L * 1000L
            val maxAge = 183L * 24L * 60L * 60L * 1000L
            val options = (receivedYear - 1..receivedYear + 1).mapNotNull { year ->
                val ms = validPersianDate(year, month, day, hour, minute, second) ?: return@mapNotNull null
                val delta = receivedAt - ms
                if (delta >= -tolerance && delta <= maxAge) ms else null
            }
            val chosen = options.minByOrNull { kotlin.math.abs(receivedAt - it) }
                ?: return DateResolution(invalid = true)
            return DateResolution(partsFromMillis(chosen), DateConfidence.INFERRED_YEAR)
        }

        // Compact MMDD-HH:mm date used by some bank SMS templates (e.g. 0908-22:39).
        val compactMatch = compactMonthDay.find(text)
        if (compactMatch != null) {
            val month = intGroup(compactMatch, 1, -1)
            val day = intGroup(compactMatch, 2, -1)
            val hour = intGroup(compactMatch, 3, -1)
            val minute = intGroup(compactMatch, 4, -1)
            val second = intGroup(compactMatch, 5)
            if (month !in 1..12 || day !in 1..31 || !validTime(hour, minute, second)) return DateResolution(invalid = true)
            val tolerance = 6L * 60L * 60L * 1000L
            val maxAge = 183L * 24L * 60L * 60L * 1000L
            val options = (receivedYear - 1..receivedYear + 1).mapNotNull { year ->
                val ms = validPersianDate(year, month, day, hour, minute, second) ?: return@mapNotNull null
                val delta = receivedAt - ms
                if (delta >= -tolerance && delta <= maxAge) ms else null
            }
            val chosen = options.minByOrNull { kotlin.math.abs(receivedAt - it) }
                ?: return DateResolution(invalid = true)
            return DateResolution(partsFromMillis(chosen), DateConfidence.INFERRED_YEAR)
        }

        // Day-only date: infer the nearest valid occurrence in the 45 days before receipt.
        // A day number by itself is too ambiguous outside this short window, so do not guess.
        val dayMatch = dayWithTime.find(text)
        val standaloneDay = if (dayMatch == null) Regex("(?m)^\\s*(\\d{1,2})\\s*$").find(text) else null
        if (dayMatch != null || standaloneDay != null) {
            val day = if (dayMatch != null) intGroup(dayMatch, 1, -1) else intGroup(standaloneDay!!, 1, -1)
            val hour = if (dayMatch != null) intGroup(dayMatch, 2) else receivedHour
            val minute = if (dayMatch != null) intGroup(dayMatch, 3) else receivedMinute
            val second = if (dayMatch != null) intGroup(dayMatch, 4) else receivedSecond
            if (day !in 1..31 || !validTime(hour, minute, second)) return DateResolution(invalid = true)
            val lowerBound = receivedAt - 45L * 24L * 60L * 60L * 1000L
            val upperBound = receivedAt + 5L * 60L * 1000L
            val options = mutableListOf<Long>()
            for (year in receivedYear - 1..receivedYear) for (month in 1..12) {
                val ms = validPersianDate(year, month, day, hour, minute, second) ?: continue
                if (ms in lowerBound..upperBound) options += ms
            }
            val chosen = options.maxOrNull() ?: return DateResolution(invalid = true)
            return DateResolution(partsFromMillis(chosen), DateConfidence.INFERRED_MONTH)
        }

        // Time only: the provider's SMS receipt date is the best available date anchor.
        val timeMatch = timeOnly.find(text)
        if (timeMatch != null) {
            val hour = intGroup(timeMatch, 1, -1)
            val minute = intGroup(timeMatch, 2, -1)
            val second = intGroup(timeMatch, 3)
            if (!validTime(hour, minute, second)) return DateResolution(invalid = true)
            val sameDay = validPersianDate(receivedYear, receivedMonth, receivedDay, hour, minute, second)
                ?: return DateResolution(invalid = true)
            // Some banks omit the date and send only HH:mm:ss. If the SMS arrived shortly
            // after midnight but its transaction time is late evening, the transaction
            // almost certainly belongs to the previous local calendar day.
            val resolvedMillis = if (sameDay - receivedAt > 6L * 60L * 60L * 1000L) {
                PersianCalendar().apply {
                    timeInMillis = sameDay
                    add(PersianCalendar.DAY_OF_MONTH, -1)
                }.timeInMillis
            } else sameDay
            return DateResolution(partsFromMillis(resolvedMillis), DateConfidence.RECEIPT_TIMESTAMP)
        }

        // No date or time in the text: keep the exact SMS provider timestamp.
        return DateResolution()
    }

}
