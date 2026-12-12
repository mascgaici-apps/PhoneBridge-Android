package com.phonebridge.android;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Selects only a state explicitly reported by the connected device's One UI build. */
final class DeviceStateSelectionPolicy {
    private static final Pattern STATE_PATTERN = Pattern.compile(
            "identifier\\s*=\\s*(\\d+)\\s*,\\s*name\\s*=\\s*'([^']+)'");

    private DeviceStateSelectionPolicy() { }

    static String findTargetStateId(String output, String mode) {
        if (output == null || mode == null) return null;
        Matcher matcher = STATE_PATTERN.matcher(output);
        String fallback = null;
        int fallbackRank = Integer.MAX_VALUE;
        while (matcher.find()) {
            String id = matcher.group(1);
            String name = matcher.group(2).toUpperCase(Locale.ROOT);
            if ("dual".equals(mode)) {
                if ("CONCURRENT_INNER_DEFAULT".equals(name)) return id;
                if (fallback == null && name.startsWith("CONCURRENT") && name.contains("INNER")) {
                    fallback = id;
                }
            } else if ("cover".equals(mode)) {
                if ("CLOSED".equals(name)) return id;
                if ("FOLDED".equals(name) && fallback == null) fallback = id;
            } else if ("inner".equals(mode)) {
                int rank = "OPENED".equals(name) ? 0
                        : ("OPEN".equals(name) ? 1 : ("UNFOLDED".equals(name) ? 2 : Integer.MAX_VALUE));
                if (rank < fallbackRank) {
                    fallbackRank = rank;
                    fallback = id;
                }
            } else {
                return null;
            }
        }
        return fallback;
    }
}
