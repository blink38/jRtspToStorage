package org.jrtsptostorage.recording;

import java.util.concurrent.CompletableFuture;

/** A running ffmpeg process. */
public interface RecordingHandle {

    /** Graceful stop: sends {@code q} on stdin so the current segment is finalised. */
    void graceStop();

    /** Kills the process. */
    void forceStop();

    /**
     * Completes when the process exits: normally (exit code 0) or exceptionally (non-zero exit, start failure).
     * The masked ffmpeg error message is carried by the exception.
     */
    CompletableFuture<Void> completion();
}
