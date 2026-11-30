package org.jrtsptostorage.util;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Segment file name {@code <camera>_yyyyMMdd_HHmmss.mkv}, as produced by ffmpeg ({@code -strftime 1}).
 * The timestamp is server local time (Europe/Paris).
 */
public record SegmentName(String camera, LocalDateTime start) {

    public static final String EXTENSION = ".mkv";
    /** ffmpeg output pattern suffix appended to {@code <dir>/<camera>}. */
    public static final String FFMPEG_PATTERN_SUFFIX = "_%Y%m%d_%H%M%S" + EXTENSION;

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss").withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern FILE = Pattern.compile("^([a-z0-9_-]+)_(\\d{8}_\\d{6})\\.mkv$");

    /** Parses a bare file name (no directory). Empty if it is not a segment name. */
    public static Optional<SegmentName> parse(String fileName) {
        Matcher m = FILE.matcher(fileName);
        if (!m.matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new SegmentName(m.group(1), LocalDateTime.parse(m.group(2), TS)));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    public static Optional<SegmentName> parse(Path file) {
        return parse(file.getFileName().toString());
    }

    public String fileName() {
        return camera + "_" + TS.format(start) + EXTENSION;
    }

    @Override
    public String toString() {
        return fileName();
    }
}
