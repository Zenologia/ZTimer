package com.zenologia.ztimer.util;

import java.util.Locale;

public final class TimeFormatter {

    private TimeFormatter() {
    }

    public static String formatMillis(long millis, String pattern) {
        long totalSeconds = millis / 1000L;
        long minutes = totalSeconds / 60L;
        long seconds = totalSeconds % 60L;
        if ("HH:mm:ss".equalsIgnoreCase(pattern)) {
            return String.format(Locale.ROOT, "%02d:%02d:%02d", minutes / 60L, minutes % 60L, seconds);
        }
        return String.format(Locale.ROOT, "%d:%02d", minutes, seconds);
    }
}
