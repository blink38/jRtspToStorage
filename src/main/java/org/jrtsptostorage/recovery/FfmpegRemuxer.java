package org.jrtsptostorage.recovery;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.jrtsptostorage.config.RecordingProperties;
import org.jrtsptostorage.util.RtspUrls;
import org.springframework.stereotype.Component;

import lombok.extern.log4j.Log4j2;

/**
 * Rebuilds an indexed Matroska file from a (possibly truncated, non-indexed) one with
 * {@code ffmpeg -hide_banner -loglevel error -i in -map 0 -c copy -f matroska out} — no re-encoding.
 */
@Log4j2
@Component
public class FfmpegRemuxer {

    static final Duration TIMEOUT = Duration.ofMinutes(5);
    private static final int MAX_OUTPUT = 4_096;

    private final Path ffmpeg;

    public FfmpegRemuxer(RecordingProperties recording) {
        this.ffmpeg = recording.ffmpegPath();
    }

    /**
     * Remuxes {@code input} into {@code output} (overwritten). A truncated input makes ffmpeg complain or exit
     * with an error, so success is judged on the result only: a non-empty output file.
     *
     * @throws IOException if ffmpeg cannot be run or produced nothing usable
     */
    public void remux(Path input, Path output) throws IOException, InterruptedException {
        Files.deleteIfExists(output);
        List<String> command = List.of(ffmpeg.toString(), "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                "-i", input.toString(), "-map", "0", "-c", "copy", "-f", "matroska", output.toString());
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
                .start();
        AtomicReference<String> outputHolder = new AtomicReference<>("");
        Thread reader = Thread.ofPlatform().daemon().name("ffmpeg-remux-output").start(() -> {
            try (InputStream in = process.getInputStream()) {
                outputHolder.set(readBounded(in));
            } catch (IOException ignored) {
                // process killed
            }
        });
        try {
            if (!process.waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IOException("ffmpeg remux timed out after " + TIMEOUT.toMinutes() + " min");
            }
            reader.join(Duration.ofSeconds(5));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        String ffmpegOutput = outputHolder.get();
        int exit = process.exitValue();
        long size = Files.exists(output) ? Files.size(output) : 0;
        if (size == 0) {
            throw new IOException("ffmpeg remux produced no output (exit " + exit + "): "
                    + RtspUrls.mask(ffmpegOutput.strip()));
        }
        if (exit != 0 || !ffmpegOutput.isBlank()) {
            log.info("Remux of {} completed with warnings (exit {}, input probably truncated): {}",
                    input.getFileName(), exit, RtspUrls.mask(ffmpegOutput.strip()));
        }
    }

    /** Reads the whole stream (so ffmpeg never blocks on a full pipe) but keeps only the first bytes. */
    private static String readBounded(InputStream in) throws IOException {
        byte[] kept = new byte[MAX_OUTPUT];
        int keptLength = 0;
        byte[] buffer = new byte[1_024];
        int n;
        while ((n = in.read(buffer)) >= 0) {
            int copy = Math.min(n, MAX_OUTPUT - keptLength);
            if (copy > 0) {
                System.arraycopy(buffer, 0, kept, keptLength, copy);
                keptLength += copy;
            }
        }
        return new String(kept, 0, keptLength, StandardCharsets.UTF_8);
    }
}
