package org.jrtsptostorage.recording;

import com.github.kokorin.jaffree.ffmpeg.FFmpegResult;
import com.github.kokorin.jaffree.log.LogMessage;
import com.github.kokorin.jaffree.process.StdReader;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.util.RtspUrls;

/**
 * Replaces Jaffree's stderr reader (which logs every raw ffmpeg line, URL and password included). Each line is
 * masked with {@link RtspUrls#mask} (plus literal password removal as a second barrier) before being logged or
 * kept; the last lines are kept for the completion exception.
 */
@Log4j2
final class StderrRelay implements StdReader<FFmpegResult> {

    static final int RECENT_LINES = 5;
    /** Periodic statistics ffmpeg prints on stderr ({@code frame=  12 fps=...}, {@code size=...}). */
    private static final Pattern STATS = Pattern.compile("^\\s*(frame|size)=.*");
    private static final int MIN_SECRET_LENGTH = 3;

    private final String camera;
    private final List<String> secrets;
    private final Deque<String> recent = new ArrayDeque<>();

    StderrRelay(String camera, String password) {
        this.camera = camera;
        List<String> s = new ArrayList<>();
        if (password != null && password.length() >= MIN_SECRET_LENGTH) {
            s.add(password);
            String encoded = RtspUrls.withCredentials("rtsp://h", "u", password);
            s.add(encoded.substring("rtsp://u:".length(), encoded.length() - "@h".length()));
        }
        this.secrets = List.copyOf(s);
    }

    @Override
    public FFmpegResult read(InputStream stdErr) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stdErr, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                accept(line);
            }
        } catch (IOException e) {
            log.debug("Camera {}: ffmpeg stderr closed ({})", camera, e.getMessage());
        }
        // ProcessHandler requires a non-null result on exit code 0.
        return new FFmpegResult(null, null, null, null, null, null);
    }

    /** Benign timestamp warnings, logged at DEBUG and never kept as the "last error". */
    static final java.util.regex.Pattern TIMESTAMP_NOISE = java.util.regex.Pattern.compile(
            "Non-monotonic DTS|non monotonically increasing dts|Timestamps are unset in a packet"
                    + "|Starting new cluster due to timestamp|^\\s*Last message repeated \\d+ times");

    void accept(String raw) {
        if (raw.isBlank() || STATS.matcher(raw).matches()) {
            return;
        }
        String masked = mask(raw).strip();
        if (TIMESTAMP_NOISE.matcher(masked).find()) {
            // expected with -use_wallclock_as_timestamps (packets arriving in bursts): hundreds per minute
            log.debug("Camera {}: ffmpeg: {}", camera, masked);
            return;
        }
        log.warn("Camera {}: ffmpeg: {}", camera, masked);
        synchronized (recent) {
            recent.addLast(masked);
            while (recent.size() > RECENT_LINES) {
                recent.removeFirst();
            }
        }
    }

    String mask(String text) {
        String masked = RtspUrls.mask(text);
        for (String secret : secrets) {
            masked = masked.replace(secret, "***");
        }
        return masked;
    }

    List<String> recentLines() {
        synchronized (recent) {
            return List.copyOf(recent);
        }
    }

    Optional<String> lastLine() {
        synchronized (recent) {
            return Optional.ofNullable(recent.peekLast());
        }
    }

    /** Never hand raw lines back to Jaffree (they would end up in JaffreeAbnormalExitException). */
    @Override
    public List<LogMessage> getErrorLogMessages() {
        return List.of();
    }
}
