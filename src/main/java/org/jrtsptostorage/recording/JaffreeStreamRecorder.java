package org.jrtsptostorage.recording;

import com.github.kokorin.jaffree.ffmpeg.FFmpegProgress;
import com.github.kokorin.jaffree.ffmpeg.FFmpegResultFuture;
import com.github.kokorin.jaffree.process.JaffreeAbnormalExitException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.config.RecordingProperties;
import org.springframework.stereotype.Component;

/**
 * Runs ffmpeg through Jaffree ({@link RecorderFFmpeg}). Progress (size, frames) is relayed to the
 * {@link RecorderListener}; ffmpeg stderr is masked by {@link StderrRelay}; the completion future fails with a
 * {@link FfmpegExitException} carrying only masked text.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class JaffreeStreamRecorder implements StreamRecorder {

    private final RecordingProperties recording;
    private final FfmpegCommandBuilder commandBuilder;

    @Override
    public RecordingHandle start(RecordingRequest request, RecorderListener listener) {
        String camera = request.camera();
        StderrRelay stderr = new StderrRelay(camera, request.password());
        ProcessStopper stopper = new ProcessStopper();
        RecorderFFmpeg ffmpeg = new RecorderFFmpeg(recording.ffmpegPath(), commandBuilder, request, stderr, stopper);
        ffmpeg.setProgressListener(progress -> relay(camera, listener, progress));

        FFmpegResultFuture future = ffmpeg.executeAsync(
                runnable -> Thread.ofPlatform().daemon().name("ffmpeg-" + camera).start(runnable));

        CompletableFuture<Void> completion = new CompletableFuture<>();
        future.toCompletableFuture().whenComplete((result, error) -> {
            if (error == null) {
                completion.complete(null);
            } else {
                completion.completeExceptionally(translate(error, stopper, stderr));
            }
        });
        return new Handle(stopper, completion);
    }

    private static void relay(String camera, RecorderListener listener, FFmpegProgress progress) {
        try {
            listener.onProgress(orUnknown(progress.getSize()), orUnknown(progress.getFrame()),
                    orUnknown(progress.getTimeMicros()));
        } catch (RuntimeException e) {
            log.warn("Camera {}: progress listener failed: {}", camera, e.toString());
        }
    }

    private static long orUnknown(Long value) {
        return value == null ? -1 : value;
    }

    /** Builds a masked exception; the original Jaffree exception is not chained (never risk raw text). */
    static FfmpegExitException translate(Throwable error, ProcessStopper stopper, StderrRelay stderr) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        int exitCode = stopper.exitCode().orElse(-1);
        String last = stderr.lastLine().orElse(null);
        String message;
        if (cause instanceof JaffreeAbnormalExitException) {
            message = "ffmpeg exited with status " + exitCode + (last != null ? ": " + last : "");
        } else {
            Throwable root = cause;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            String detail = root == cause ? String.valueOf(cause.getMessage())
                    : cause.getMessage() + " (" + root.getClass().getSimpleName() + ": " + root.getMessage() + ")";
            message = "ffmpeg failed: " + stderr.mask(detail) + (last != null ? " — last output: " + last : "");
        }
        return new FfmpegExitException(message, exitCode, stderr.recentLines());
    }

    private record Handle(ProcessStopper stopper, CompletableFuture<Void> completion) implements RecordingHandle {

        @Override
        public void graceStop() {
            stopper.graceStop();
        }

        @Override
        public void forceStop() {
            stopper.forceStop();
        }
    }
}
