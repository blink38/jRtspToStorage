package org.jrtsptostorage.alerting;

import java.time.Duration;
import java.util.Locale;

/** French formatting helpers for alert texts. */
final class AlertTexts {

    private AlertTexts() {
    }

    /** {@code 45 s}, {@code 5 min}, {@code 1 h}, {@code 1 h 30 min}, {@code 2 j 3 h}. */
    static String duration(Duration d) {
        long seconds = Math.max(0, d.toSeconds());
        if (seconds < 60) {
            return seconds + " s";
        }
        long minutes = seconds / 60;
        if (minutes < 60) {
            return minutes + " min";
        }
        long hours = minutes / 60;
        long remMinutes = minutes % 60;
        if (hours < 24) {
            return remMinutes == 0 ? hours + " h" : hours + " h " + remMinutes + " min";
        }
        long days = hours / 24;
        long remHours = hours % 24;
        return remHours == 0 ? days + " j" : days + " j " + remHours + " h";
    }

    /** Size in French units: {@code 512 o}, {@code 3,4 Mo}, {@code 6,8 Go}. */
    static String size(long bytes) {
        if (bytes < 1024) {
            return bytes + " o";
        }
        String[] units = {"Ko", "Mo", "Go", "To"};
        double value = bytes;
        int unit = -1;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return String.format(Locale.FRANCE, "%.1f %s", value, units[unit]);
    }

    /** {@code 1 segment}, {@code 3 segments}. */
    static String plural(long count, String singular, String plural) {
        return count + " " + (count > 1 ? plural : singular);
    }
}
