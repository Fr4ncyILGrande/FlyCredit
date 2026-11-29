package it.flycredit.core;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class FlightMeterTest {
    @Test void queryingLiveUsageCannotSpendOrRefundTheSameIntervalTwice() {
        var meter = new FlightMeter(1_000, 100_000_000L);
        meter.update(100_000_000L, true);
        assertEquals(1_000, meter.remainingMillisAt(90_000_000L));
        assertEquals(750, meter.remainingMillisAt(350_000_000L));
        assertEquals(0, meter.remainingMillisAt(2_000_000_000L));
        meter.update(400_000_000L, false);
        assertEquals(700, meter.remainingMillisAt(3_000_000_000L));
    }
    @Test void aStaleClockSampleCannotPauseOrChargeTheSameIntervalTwice() {
        var meter = new FlightMeter(100, 0);
        meter.update(0, true);
        meter.update(50_000_000, true);
        meter.update(25_000_000, false);
        meter.update(75_000_000, true);
        assertEquals(25, meter.remainingMillis());
    }
    @Test void subMillisecondRemainderIsNotReportedAsExhaustedOrLostAtSettlement() {
        var meter = new FlightMeter(2, 0);
        meter.update(0, true);
        meter.update(1_100_000L, false);
        assertEquals(1, meter.remainingMillis());
        assertFalse(meter.exhausted());
        meter.update(2_000_000L, true);
        meter.update(2_900_000L, false);
        assertEquals(0, meter.remainingMillis());
        assertTrue(meter.exhausted());
    }
    @Test void groundAndPausedIntervalsDoNotConsume() {
        var meter = new FlightMeter(60_000, 0);
        meter.update(10_000_000_000L, true);
        assertEquals(60_000, meter.remainingMillis());
        meter.update(15_000_000_000L, false);
        assertEquals(55_000, meter.remainingMillis());
        meter.update(80_000_000_000L, false);
        assertEquals(55_000, meter.remainingMillis());
    }
    @Test void rapidlyTogglingDoesNotRoundEachChargeAway() {
        var meter = new FlightMeter(10, 0);
        for (int i = 0; i < 20; i++) {
            meter.update(i * 500_000L, true);
            meter.update(i * 500_000L + 500_000L, false);
        }
        assertTrue(meter.exhausted());
    }
    @Test void lagUsesRealElapsedTimeAndNeverNegative() {
        var meter = new FlightMeter(1000, 0);
        meter.update(0, true);
        meter.update(5_000_000_000L, true);
        assertTrue(meter.exhausted());
        assertEquals(0, meter.remainingMillis());
    }

    @Test void pendingLandingsAndTakeoffsKeepSubMillisecondPrecisionWithoutChangingTheClock() {
        var meter = new FlightMeter(3, 0);
        meter.update(0, true); meter.update(600_000, false);
        assertEquals(2, meter.projectedMillis(2_000_000, 900_000, true));
        assertEquals(3, meter.remainingMillisAt(2_000_000));
        assertEquals(3, meter.projectedMillis(2_000_000, 100_000, true));
        assertEquals(3, meter.projectedMillis(1_000_000, 1_300_000, true));
        meter.update(900_000, true);
        assertEquals(2, meter.projectedMillis(3_000_000, 2_000_000, false));
        assertEquals(1, meter.remainingMillisAt(3_000_000));
    }
}
