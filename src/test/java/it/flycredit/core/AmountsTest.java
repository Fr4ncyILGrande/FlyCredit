package it.flycredit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class AmountsTest {
    @Test void compactFormattingMatchesTheExistingDisplayAcrossAllTimeBoundaries() {
        var locale = java.util.Locale.ROOT;
        for (long millis : new long[]{-1, 0, 1, 999, 1_000, 9_999, 59_000, 59_001, 60_001, 599_000,
                3_599_000, 3_599_001, 3_600_000, 36_000_000, Amounts.MAX_MILLIS, Long.MAX_VALUE}) {
            long seconds = Math.max(0, millis) / 1_000;
            String chat = seconds >= 3_600 ? String.format(locale, "%dh %02dm %02ds", seconds / 3_600, seconds / 60 % 60, seconds % 60)
                    : seconds >= 60 ? String.format(locale, "%dm %02ds", seconds / 60, seconds % 60) : seconds + "s";
            long up = Math.ceilDiv(Math.max(0, millis), 1_000L);
            String bar = up >= 3_600 ? String.format(locale, "%d:%02d:%02d", up / 3_600, up / 60 % 60, up % 60)
                    : String.format(locale, "%02d:%02d", up / 60, up % 60);
            assertEquals(chat, Amounts.format(millis)); assertEquals(bar, Amounts.clock(millis));
        }
    }
    @Test void formatsChatDurationsWithoutEmptyHoursAndRoundsTheCountdownUp() {
        assertEquals("5s", Amounts.format(5000));
        assertEquals("1m 54s", Amounts.format(114_000));
        assertEquals("2h 03m 04s", Amounts.format(7_384_000));
        assertEquals("00:01", Amounts.clock(1));
        assertEquals("01:00", Amounts.clock(59_001));
        assertEquals("00:00", Amounts.clock(0));
        assertEquals("59:59", Amounts.clock(3_599_000));
        assertEquals("1:00:00", Amounts.clock(3_599_001));
        assertEquals("2:03:04", Amounts.clock(7_384_000));
    }
    @ParameterizedTest
    @ValueSource(strings = {"1.54", "1,54"})
    void readsSecondsAfterEitherSeparator(String input) {
        assertEquals(114_000, Amounts.minutes(input));
    }

    @Test void readsWholeMinutesAndDurationsShorterThanTwoMinutes() {
        assertEquals(60_000, Amounts.minutes("1"));
        assertEquals(60_000, Amounts.minutes("1m"));
        assertEquals(60_000, Amounts.minutes("1M"));
        assertEquals(65_000, Amounts.minutes("1.05"));
        assertEquals(90_000, Amounts.minutes("1,30"));
        assertEquals(1000, Amounts.minutes("0.01"));
        assertEquals(59_000, Amounts.minutes("0,59"));
    }

    @Test void requiresPositiveTimeWithinTheAccountLimit() {
        assertThrows(CreditException.class, () -> Amounts.minutes("0,00"));
        assertEquals(Amounts.MAX_MILLIS, Amounts.minutes("5256000.00"));
        assertEquals(Amounts.MAX_MILLIS - 1000, Amounts.minutes("5255999.59"));
        assertThrows(CreditException.class, () -> Amounts.minutes("5256000.01"));
        assertThrows(CreditException.class, () -> Amounts.minutes("99999999999999999999999"));
        assertThrows(CreditException.class, () -> Amounts.minutes("0"));
        assertThrows(CreditException.class, () -> Amounts.minutes("0.00"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "1,5", "1.60", "0,99", "1.", ".30", "1.234", "1,2.30", "-1", "1e9"})
    void rejectsAmbiguousOrInvalidAmounts(String input) {
        CreditException error = assertThrows(CreditException.class, () -> Amounts.minutes(input));
        assertEquals("amount.format", error.key());
    }
}
