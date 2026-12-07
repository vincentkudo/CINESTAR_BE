package com.cinema.user_service.support;

import java.util.regex.Pattern;

public final class CccdMask {
    private static final Pattern LAST_FIVE = Pattern.compile("[0-9]{5}");

    private CccdMask() {}

    public static boolean isValidLastFive(String value) {
        return value != null && LAST_FIVE.matcher(value).matches();
    }

    public static String mask(String lastFive) {
        return isValidLastFive(lastFive) ? "xxxxxxx" + lastFive : null;
    }
}
