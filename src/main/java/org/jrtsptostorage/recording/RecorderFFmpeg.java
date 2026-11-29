package org.jrtsptostorage.recording;

import com.github.kokorin.jaffree.ffmpeg.FFmpeg;
import com.github.kokorin.jaffree.ffmpeg.FFmpegResult;
import com.github.kokorin.jaffree.ffmpeg.OutputListener;
import com.github.kokorin.jaffree.ffmpeg.ProgressListener;
import com.github.kokorin.jaffree.process.ProcessHandler;
import com.github.kokorin.jaffree.process.ProcessHelper;
import com.github.kokorin.jaffree.process.StdReader;
import com.github.kokorin.jaffree.process.Stopper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.util.RtspUrls;

/**
 * Jaffree {@link FFmpeg} adapted for recording:
 * <ul>
 *   <li>the argument list is exactly {@link FfmpegCommandBuilder}'s (Jaffree would otherwise prepend
 *       {@code -loglevel level+info} and {@code -n}); only {@code -progress tcp://127.0.0.1:<port>} is added;</li>
 *   <li>stderr goes to {@link StderrRelay} (masking) instead of Jaffree's reader that logs raw lines;</li>
 *   <li>stdout is discarded instead of being logged raw;</li>
 *   <li>stopping goes through {@link ProcessStopper} (real kill on forceStop);</li>
 *   <li>the command line is never logged unmasked ({@link QuietProcessHandler}).</li>
 * </ul>
 * The process is started by {@link QuietProcessHandler}: Jaffree's ProcessHandler would log the raw command line
 * (password included) at INFO. Jaffree loggers are additionally raised to WARN in application.yml.
 */
@Log4j2
final class RecorderFFmpeg extends FFmpeg {

    private final Path executable;
    private final FfmpegCommandBuilder commandBuilder;
    private final RecordingRequest request;
    private final StderrRelay stderr;
    private final ProcessStopper stopper;
    private volatile String progressUrl;
    private volatile ProgressListener progressListener;

    RecorderFFmpeg(Path executable, FfmpegCommandBuilder commandBuilder, RecordingRequest request,
            StderrRelay stderr, ProcessStopper stopper) {
        super(executable);
        this.executable = executable;
        this.commandBuilder = commandBuilder;
        this.request = request;
        this.stderr = stderr;
        this.stopper = stopper;
    }

    @Override
    public FFmpeg setProgressListener(ProgressListener listener) {
        this.progressListener = listener;
        return super.setProgressListener(listener);
    }

    /**
     * Same wiring as {@link FFmpeg#createProcessHandler()} (no Jaffree inputs/outputs are used, so the progress
     * server is the only helper) but with a {@link QuietProcessHandler} that never logs the command line.
     */
    @Override
    protected ProcessHandler<FFmpegResult> createProcessHandler() {
        List<ProcessHelper> helpers = new ArrayList<>();
        ProcessHelper progressHelper = createProgressHelper(progressListener);
        if (progressHelper != null) {
            helpers.add(progressHelper);
        }
        ProcessHandler<FFmpegResult> handler = new QuietProcessHandler(executable)
                .setStdErrReader(createStdErrReader(null))
                .setStdOutReader(createStdOutReader())
                .setHelpers(helpers);
        return handler.setArguments(buildArguments());
    }

    /** Called by Jaffree with the progress server URL before {@link #buildArguments()}. */
    @Override
    protected void setProgress(String progress) {
        this.progressUrl = progress;
        super.setProgress(progress);
    }

    @Override
    protected List<String> buildArguments() {
        List<String> args = commandBuilder.build(request, progressUrl);
        log.debug("Camera {}: ffmpeg arguments: {}", request.camera(), RtspUrls.mask(String.join(" ", args)));
        return args;
    }

    @Override
    protected Stopper createStopper() {
        return stopper;
    }

    @Override
    protected StdReader<FFmpegResult> createStdErrReader(OutputListener listener) {
        return stderr;
    }

    @Override
    protected StdReader<FFmpegResult> createStdOutReader() {
        return new DiscardingReader();
    }

    /** Drains stdout without logging it. */
    private static final class DiscardingReader implements StdReader<FFmpegResult> {

        @Override
        public FFmpegResult read(InputStream stdOut) {
            byte[] buffer = new byte[4096];
            try {
                while (stdOut.read(buffer) >= 0) {
                    // discard
                }
            } catch (IOException ignored) {
                // stream closed when the process ends
            }
            return null;
        }

        @Override
        public List<com.github.kokorin.jaffree.log.LogMessage> getErrorLogMessages() {
            return List.of();
        }
    }
}
