package it.flycredit.core;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Amounts {
    private Amounts() {}
    // Each account can hold up to ten years of flight time, including reservations.
    public static final long MAX_MILLIS = 315_360_000_000L;
    private static final Pattern DURATION = Pattern.compile("([0-9]+)(?:[mM]|[.,]([0-5][0-9]))?");

    public static long minutes(String text) {
        if (text == null) throw new CreditException("amount.format");
        Matcher duration = DURATION.matcher(text);
        if (!duration.matches()) throw new CreditException("amount.format");
        try {
            long minutes = Long.parseLong(duration.group(1));
            long seconds = duration.group(2) == null ? 0 : Integer.parseInt(duration.group(2));
            long millis = Math.addExact(Math.multiplyExact(minutes, 60_000L), seconds * 1000L);
            if (millis == 0) throw new CreditException("amount.zero");
            if (millis > MAX_MILLIS) throw new CreditException("amount.range");
            return millis;
        } catch (ArithmeticException | NumberFormatException ex) {
            throw new CreditException("amount.range");
        }
    }
    public static String format(long millis) {
        long seconds = Math.max(0, millis) / 1000;
        if (seconds >= 3600) return seconds / 3600 + "h " + twoDigits(seconds / 60 % 60) + "m " + twoDigits(seconds % 60) + "s";
        if (seconds >= 60) return seconds / 60 + "m " + twoDigits(seconds % 60) + "s";
        return seconds + "s";
    }
    public static String clock(long millis) {
        long seconds = Math.ceilDiv(Math.max(0, millis), 1000);
        if (seconds >= 3600) return seconds / 3600 + ":" + twoDigits(seconds / 60 % 60) + ":" + twoDigits(seconds % 60);
        return twoDigits(seconds / 60) + ":" + twoDigits(seconds % 60);
    }
    private static String twoDigits(long value) { return value < 10 ? "0" + value : Long.toString(value); }
}
