package org.jrtsptostorage.it.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Local command-line tools used by the integration tests (ffmpeg, ffprobe, ssh-keygen). */
public final class Tools {

    private static Boolean libx265;

    private Tools() {
    }

    public static Path ffmpeg() {
        return find("ffmpeg");
    }

    public static Path ffprobe() {
        return find("ffprobe");
    }

    public static boolean available(String tool) {
        try {
            find(tool);
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }

    /** True if the local ffmpeg can encode HEVC (needed by the C6N-like fake cameras). */
    public static synchronized boolean hasLibx265() {
        if (libx265 == null) {
            try {
                libx265 = run(List.of(ffmpeg().toString(), "-hide_banner", "-encoders"), 30).output()
                        .contains("libx265");
            } catch (RuntimeException e) {
                libx265 = false;
            }
        }
        return libx265;
    }

    private static Path find(String tool) {
        for (String dir : List.of("/usr/bin", "/usr/local/bin")) {
            Path p = Path.of(dir, tool);
            if (Files.isExecutable(p)) {
                return p;
            }
        }
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(java.io.File.pathSeparator)) {
                Path p = Path.of(dir, tool);
                if (Files.isExecutable(p)) {
                    return p;
                }
            }
        }
        throw new IllegalStateException(tool + " not found");
    }

    public record Result(int exitCode, String output) {
    }

    /** Runs a command, merging stderr into stdout; fails if it does not end within {@code timeoutSeconds}. */
    public static Result run(List<String> command, long timeoutSeconds) {
        try {
            Process p = new ProcessBuilder(new ArrayList<>(command)).redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
                    .start();
            byte[][] out = new byte[1][];
            Thread reader = Thread.ofVirtual().start(() -> {
                try {
                    out[0] = p.getInputStream().readAllBytes();
                } catch (IOException e) {
                    out[0] = new byte[0];
                }
            });
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IllegalStateException("Timeout running " + command.get(0));
            }
            reader.join(5_000);
            return new Result(p.exitValue(), out[0] == null ? "" : new String(out[0], StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot run " + command.get(0), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Generates an unencrypted ed25519 key pair; returns the private key path ({@code .pub} next to it). */
    public static Path generateEd25519Key(Path dir, String name) {
        try {
            Files.createDirectories(dir);
            Path key = dir.resolve(name);
            Files.deleteIfExists(key);
            Files.deleteIfExists(dir.resolve(name + ".pub"));
            Result r = run(List.of(find("ssh-keygen").toString(), "-q", "-t", "ed25519", "-N", "", "-C",
                    "jrtsp-it", "-f", key.toString()), 30);
            if (r.exitCode() != 0) {
                throw new IllegalStateException("ssh-keygen failed: " + r.output());
            }
            return key;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
