package org.jrtsptostorage.storage;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jrtsptostorage.util.SegmentName;

/**
 * Remote layout {@code <camera>/yyyy/MM/dd/<camera>_yyyyMMdd_HHmmss.mkv}, e.g.
 * {@code salon_20261129_184500.mkv -> salon/2026/11/29/salon_20261129_184500.mkv}.
 */
public final class RemotePathResolver {

    private static final Pattern DATED_KEY = Pattern.compile("^([a-z0-9_-]+)/(\\d{4})/(\\d{2})/(\\d{2})(/.*)?$");

    private RemotePathResolver() {
    }

    public static String remoteKey(SegmentName name) {
        LocalDate d = name.start().toLocalDate();
        return "%s/%04d/%02d/%02d/%s".formatted(
                name.camera(), d.getYear(), d.getMonthValue(), d.getDayOfMonth(), name.fileName());
    }

    /** Remote key of a local segment file name; empty if the name is not a valid segment name. */
    public static Optional<String> remoteKey(String fileName) {
        return SegmentName.parse(fileName).map(RemotePathResolver::remoteKey);
    }

    /**
     * Date encoded in a remote key or directory ({@code salon/2026/11/29} or
     * {@code salon/2026/11/29/salon_20261129_184500.mkv}); empty if absent or invalid.
     */
    public static Optional<LocalDate> dateOf(String key) {
        Matcher m = DATED_KEY.matcher(key);
        if (!m.matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalDate.of(
                    Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4))));
        } catch (java.time.DateTimeException | NumberFormatException e) {
            return Optional.empty();
        }
    }
}
