package ir.roozhesab.app

import org.junit.Assert.*
import org.junit.Test

class SmsExpenseParserTest {
    @Test fun normalizesPersianAndArabicDigits() {
        assertEquals("0123456789", SmsExpenseParser.normalizeDigits("۰۱۲۳۴۵۶۷۸۹"))
        assertEquals("0123456789", SmsExpenseParser.normalizeDigits("٠١٢٣٤٥٦٧٨٩"))
    }

    @Test fun parsesNegativeAmountWhenBankMarkerIsInBodyNotSender() {
        val body = "10.6461472.1\n-500,000,000 \n09/08_12:09\nمانده: *****"
        val result = SmsExpenseParser.parseDebit("10001234", body, 1_700_000_000_000)
        assertNotNull(result)
        assertEquals(500_000_000L, result!!.amount)
        assertEquals(9, result.persianDate!!.month)
        assertEquals(8, result.persianDate.day)
        assertEquals(12, result.persianDate.hour)
        assertEquals(9, result.persianDate.minute)
    }


    @Test fun parsesTheThirdNegativeDebitOfFortyMillionRials() {
        val body = "10.6461472.1\n-40,000,000 \n09/08_14:35\n*****"
        val result = SmsExpenseParser.parseDebit("10001234", body, 1_700_000_000_000)
        assertNotNull(result)
        assertEquals(40_000_000L, result!!.amount)
        assertEquals(14, result.persianDate!!.hour)
        assertEquals(35, result.persianDate.minute)
    }

    @Test fun acceptsUnicodeMinusAndPersianDigits() {
        val body = "10.6461472.1\n−۴۰٬۰۰۰٬۰۰۰\n09/08_14:35\n*****"
        val result = SmsExpenseParser.parseDebit("10001234", body, 1_700_000_000_000)
        assertNotNull(result)
        assertEquals(40_000_000L, result!!.amount)
    }

    @Test fun parsesPositiveAmountOnlyWhenSameLineContainsDebitWord() {
        val body = "بانک سامان\nبرداشت مبلغ 559,000 پرداخت قبض\nاز 9002-888-1780635-1\nمانده 91,009,732\n1405/9/8\n19:28:45"
        val result = SmsExpenseParser.parseDebit("Saman", body, 1_700_000_000_000)
        assertNotNull(result)
        assertEquals(559_000L, result!!.amount)
        assertEquals(1405, result.persianDate!!.year)
        assertEquals(9, result.persianDate.month)
        assertEquals(8, result.persianDate.day)
        assertEquals(19, result.persianDate.hour)
        assertEquals(28, result.persianDate.minute)
        assertEquals(45, result.persianDate.second)
    }

    @Test fun parsesBothSameFormatDebitsAtSameMinute() {
        val first = "10.6461472.1\n-40,000,000 \n09/08_14:35\nمانده: 508,255,695"
        val second = "10.6461472.1\n-21,500 \n09/08_14:35\nمانده: 548,255,695"
        val a = SmsExpenseParser.parseDebit("10.6461472.1", first, 1_700_000_000_000L)
        val b = SmsExpenseParser.parseDebit("10.6461472.1", second, 1_700_000_000_000L)
        assertNotNull(a)
        assertNotNull(b)
        assertEquals(40_000_000L, a!!.amount)
        assertEquals(21_500L, b!!.amount)
    }

    @Test fun recognizesConfiguredBankSenderForNegativeDebit() {
        val body = "-40,000,000\n09/08_14:35\nمانده: 508,255,695"
        val result = SmsExpenseParser.parseDebit("10001234", body, 1_700_000_000_000L, setOf("10001234"))
        assertNotNull(result)
        assertEquals(40_000_000L, result!!.amount)
    }

    @Test fun parsesBankMelliTrailingMinusEvenWhenLineSaysTransfer() {
        val body = "بانك ملي ايران\nانتقال:511,000-\nحساب:60008\nمانده:191,265\n0908-22:39"
        val result = SmsExpenseParser.parseDebit("30009417", body, 1_795_000_000_000L)
        assertNotNull(result)
        assertEquals(511_000L, result!!.amount)
        assertEquals("بانک ملی ایران", result.bankName)
    }

    @Test fun everySignedNegativeAmountIsRetainedForUserReview() {
        val body = "تراکنش\nمبلغ: -۲۱٬۵۰۰\nانتقال وجه"
        val result = SmsExpenseParser.parseDebit("unknown", body, 1_795_000_000_000L)
        assertNotNull(result)
        assertEquals(21_500L, result!!.amount)
    }

    @Test fun configuredSenderNameIsAttachedToCandidate() {
        val body = "-40,000\nمانده:100,000"
        val result = SmsExpenseParser.parseDebit("10001234", body, 1_795_000_000_000L,
            setOf("10001234"), mapOf("10001234" to "بانک آزمایشی"))
        assertNotNull(result)
        assertEquals("بانک آزمایشی", result!!.bankName)
    }

    @Test fun identifiesCommonSenderIdsWithEditableMappingTakingPrecedence() {
        val body = "-50,000\nمانده:500,000"
        val melli = SmsExpenseParser.parseDebit("30009417", body, 1_795_000_000_000L)
        assertEquals("بانک ملی ایران", melli!!.bankName)
        val saman = SmsExpenseParser.parseDebit("۲۰۰۰۰", body, 1_795_000_000_000L)
        assertEquals("بانک سامان", saman!!.bankName)
        val custom = SmsExpenseParser.parseDebit("20000", body, 1_795_000_000_000L,
            bankMappings = mapOf("20000" to "سامان شخصی"))
        assertEquals("سامان شخصی", custom!!.bankName)
    }


    @Test fun parsesParsianSuccessfulPaymentWithoutNegativeSign() {
        val body = "پرداخت شما در بانک پارسیان به مبلغ 341000 ریال با موفقیت انجام شد.\nشناسه پرداخت :5152248"
        val result = SmsExpenseParser.parseDebit("300054", body, 1_795_000_000_000L)
        assertNotNull(result)
        assertEquals(341_000L, result!!.amount)
        assertEquals("بانک پارسیان", result.bankName)
    }

    @Test fun parsesBankMehrTrailingMinusAndPersianDate() {
        val body = "521070010126378001\n55,028,500-\n1405/9/5-23:10\nمانده:9,684,625"
        val result = SmsExpenseParser.parseDebit("sender-mehr", body, 1_795_000_000_000L,
            knownBankSenders = setOf("sender-mehr"), bankMappings = mapOf("sender-mehr" to "بانک مهر"))
        assertNotNull(result)
        assertEquals(55_028_500L, result!!.amount)
        assertEquals(1405, result.persianDate!!.year)
        assertEquals(9, result.persianDate.month)
        assertEquals(5, result.persianDate.day)
        assertEquals(23, result.persianDate.hour)
        assertEquals(10, result.persianDate.minute)
        assertEquals("بانک مهر", result.bankName)
    }

    @Test fun rejectsOtpAndBalanceOnly() {
        assertNull(SmsExpenseParser.parseDebit("10.6461472.1", "رمز: 61021", 1L))
        assertNull(SmsExpenseParser.parseDebit("10.6461472.1", "مانده: 572,669,195", 1L))
    }

    @Test fun rejectsPositiveAmountWithoutDebitWord() {
        assertNull(SmsExpenseParser.parseDebit("Saman", "پرداخت مبلغ 559,000\nمانده 91,009,732", 1L))
    }

    @Test fun identifiesTransferNoticeSeparately() {
        assertEquals(15_000_000L, SmsExpenseParser.isTransferNotice("محرمانه\nانتقال به\n606373*1536\n15,000,000\nرمز:61021"))
    }

    @Test fun excludedSenderMatchingIgnoresCaseAndFormatting() {
        val parsed = SmsExpenseParser.parseDebit(
            sender = "M i l l i-۱۲۳",
            body = "برداشت مبلغ 500000-",
            timestamp = 1764500000000L,
            excludedSenders = setOf("milli 123")
        )
        assertNull(parsed)
    }

    @org.junit.Test
    fun excludedNonBankSenderIsIgnored() {
        val parsed = SmsExpenseParser.parseDebit(
            sender = "MILLI",
            body = "برداشت از حساب میلی مبلغ 500000-",
            timestamp = 1764500000000L,
            excludedSenders = setOf("MILLI")
        )
        org.junit.Assert.assertNull(parsed)
    }

    @Test fun parsesBankMellatShortPersianYearAndHyphenTime() {
        val result = SmsExpenseParser.parseDebit("200030", "حساب4426412448\nبرداشت3,900,000\nمانده137,582,582\n05/09/13-19:49", 1764950000000L)
        assertNotNull(result)
        assertEquals(3900000L, result!!.amount)
        assertEquals(1405, result.persianDate!!.year)
        assertEquals(9, result.persianDate.month)
        assertEquals(13, result.persianDate.day)
        assertEquals(19, result.persianDate.hour)
        assertEquals(49, result.persianDate.minute)
    }

    @Test fun stillParsesDateWithoutYear() {
        val result = SmsExpenseParser.parseDebit("sender", "برداشت 120,000\n09/08_14:35", 1764950000000L)
        assertNotNull(result)
        assertEquals(9, result!!.persianDate!!.month)
        assertEquals(8, result.persianDate.day)
        assertEquals(14, result.persianDate.hour)
    }
}


    @Test fun rejectsImpossiblePersianCalendarDate() {
        val result = SmsExpenseParser.parseDebit(
            "200030",
            "برداشت 120,000\\n1405/12/31-19:49",
            1764950000000L
        )
        assertNotNull(result)
        assertNull(result!!.persianDate)
    }

    
