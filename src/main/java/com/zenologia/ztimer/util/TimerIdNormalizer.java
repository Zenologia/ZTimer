package com.zenologia.ztimer.util;

import java.util.Locale;
import java.util.regex.Pattern;

public final class TimerIdNormalizer {

    private static final Pattern VALID_ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    public static final String RULES = "Use 1 to 64 characters (ASCII letters, digits, underscores and hyphens).";

    private TimerIdNormalizer() {
    }

    public static String normalize(String input) {
        if (input == null || !VALID_ID.matcher(input).matches()) {
            return null;
        }
        return input.toLowerCase(Locale.ROOT);
    }
}
