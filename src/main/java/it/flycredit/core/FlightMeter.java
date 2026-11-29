package it.flycredit.core;

/** Main-thread clock. Fractional milliseconds are retained, including across rapid toggles. */
public final class FlightMeter {
    private long remainingNanos;
    private long lastNanos;
    private boolean consuming;
    public FlightMeter(long millis, long now) {
        remainingNanos = Math.multiplyExact(millis, 1_000_000L);
        lastNanos = now;
    }
    public void update(long now, boolean nextConsuming) {
        long elapsed = now - lastNanos;
        if (elapsed < 0) return;
        remainingNanos = nanosAfter(elapsed);
        lastNanos = now;
        consuming = nextConsuming;
    }
    public long remainingMillis() { return Math.ceilDiv(remainingNanos, 1_000_000L); }
    private long nanosAfter(long elapsed) {
        return consuming && elapsed > 0 ? Math.max(0, remainingNanos - elapsed) : remainingNanos;
    }
    public long remainingMillisAt(long now) { return Math.ceilDiv(nanosAfter(now - lastNanos), 1_000_000L); }
    /** Read a provisional movement without committing it before Bukkit finishes dispatching the event. */
    public long projectedMillis(long now, long transitionAt, boolean nextConsuming) {
        long untilTransition = transitionAt - lastNanos;
        long afterTransition = now - transitionAt;
        if (untilTransition < 0 || afterTransition < 0) return remainingMillisAt(now);
        long left = nanosAfter(untilTransition);
        if (nextConsuming) left = Math.max(0, left - afterTransition);
        return Math.ceilDiv(left, 1_000_000L);
    }
    public boolean consuming() { return consuming; }
    public boolean exhausted() { return remainingNanos <= 0; }
}
