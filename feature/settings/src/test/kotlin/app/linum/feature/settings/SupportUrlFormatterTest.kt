package app.linum.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SupportUrlFormatterTest {

    @Test
    fun acceptsValidHttpsSupportUrlsAndCanonicalizesSchemeAndHost() {
        val raw = "  Https://YooMoney.RU/to/4100119720318562  "
        val normalized = SupportUrlFormatter.normalizeHttpsUrl(raw)
        assertEquals("https://yoomoney.ru/to/4100119720318562", normalized)
        assertEquals(
            "yoomoney.ru/to/4100119720318562",
            SupportUrlFormatter.displayLabel(normalized!!)
        )
        assertEquals(
            "yoomoney.ru/fundraise/123",
            SupportUrlFormatter.displayLabel("Https://yoomoney.ru/fundraise/123/")
        )
        assertEquals(
            "https://yoomoney.ru:443/fundraise/123",
            SupportUrlFormatter.normalizeHttpsUrl("https://yoomoney.ru:443/fundraise/123")
        )
        assertEquals(
            "https://xn--80ahd1agd.xn--p1ai/support",
            SupportUrlFormatter.normalizeHttpsUrl("https://XN--80AHD1AGD.XN--P1AI/support")
        )
    }

    @Test
    fun rejectsEmptyNonHttpsMalformedSpoofedAndNonAsciiUrls() {
        val rejected = listOf(
            "",
            "   ",
            "http://yoomoney.ru/fundraise/123",
            "javascript:alert(1)",
            "https://localhost/test",
            "https://127.0.0.1/test",
            "https://yoomoney.ru@evil.com/fundraise/123",
            "https://a.b@localhost/",
            "https://evil\\foo.bar/test",
            "https://yoomoney.ru/\"x\"",
            "https://yoomoney.ru/<script>",
            "https://localhost:.80/test",
            "https://yoomoney.ru:/test",
            "https://yoomoney.ru:0/test",
            "https://yoomoney.ru:65536/test",
            "https://yoomoney.ru:99999/test",
            "https://yoomoney.ru:abc/test",
            "https://yoomoney.ru:443:80/test",
            "https://yoo..money.ru/test",
            "https://-yoomoney.ru/test",
            "https://yoomoney-.ru/test",
            "https://yoomoney.r/test",
            "https://yoomoney.ru/a b",
            "https://yoomoney.ru/a\nb",
            "https://yoomoney.ru/a\u00A0b",
            "https://yoomoney.ru/a\u200Bb",
            "https://yoomoney.ru/\uFEFFa",
            "https://yoomoney.ru/\u202Ea",
            "https://\u0443oomoney.ru/fundraise/123",
            "https://yoomoney.ru/a%0D%0Ab",
            "https://yoomoney.ru/a%00b",
            "https://yoomoney.ru/a%7fb"
        )
        for (candidate in rejected) {
            assertNull("Expected rejection for: $candidate", SupportUrlFormatter.normalizeHttpsUrl(candidate))
        }
    }
}
