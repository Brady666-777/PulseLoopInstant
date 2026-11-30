package com.pulseloop.settings

import com.pulseloop.coach.summaries.CoachSummaryContextBuilder
import com.pulseloop.util.LocaleFormats
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.util.Locale

class AppLanguageAndLocaleTest {
    @Test
    fun `fromLanguageTag resolves simplified chinese and supported languages`() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromLanguageTag(""))
        assertEquals(AppLanguage.SIMPLIFIED_CHINESE, AppLanguage.fromLanguageTag("zh-CN"))
        assertEquals(AppLanguage.SIMPLIFIED_CHINESE, AppLanguage.fromLanguageTag("zh_CN"))
        assertEquals(AppLanguage.SIMPLIFIED_CHINESE, AppLanguage.fromLanguageTag("zh-Hans-CN"))
        assertEquals(AppLanguage.SIMPLIFIED_CHINESE, AppLanguage.fromLanguageTag("zh"))
        assertEquals(AppLanguage.RUSSIAN, AppLanguage.fromLanguageTag("ru-RU"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromLanguageTag("en-US"))
    }

    @Test
    fun `LocaleFormats resolves Chinese date and time patterns`() {
        val dt = LocalDateTime.of(2026, 11, 30, 15, 5)
        assertEquals("M月d日", LocaleFormats.pattern("MMMd", "MMM d", Locale.SIMPLIFIED_CHINESE))
        assertEquals("11月30日", LocaleFormats.formatter("MMMd", "MMM d", Locale.SIMPLIFIED_CHINESE).format(dt))
        assertEquals("15:05", LocaleFormats.formatter("jmm", "h:mm a", Locale.SIMPLIFIED_CHINESE).format(dt))
        assertEquals("2026年11月30日", LocaleFormats.formatter("yMMMd", "MMM d, y", Locale.SIMPLIFIED_CHINESE).format(dt))
        // Default English fallback remains intact for existing JVM tests
        assertEquals("MMM d", LocaleFormats.pattern("MMMd", "MMM d", Locale.US))
    }

    @Test
    fun `CoachSummaryContextBuilder preserves Simplified Chinese language tag`() {
        val sig = "1200|·|30" + CoachSummaryContextBuilder.languageSuffix("Simplified Chinese")
        assertEquals("Simplified Chinese", CoachSummaryContextBuilder.languageOf(sig))
    }
}
