package org.jrtsptostorage.recording;

/** Progress callbacks from a running recorder (used by the stall watchdog). */
@FunctionalInterface
public interface RecorderListener {

    /**
     * @param totalBytes bytes written so far by this run (may be -1 if unknown)
     * @param frames     frames processed so far by this run (may be -1 if unknown)
     */
    void onProgress(long totalBytes, long frames);

    /**
     * Progress including the muxed output time. With {@code -c copy} and the segment muxer, ffmpeg (6.x) reports
     * neither {@code frame} nor {@code total_size} on {@code -progress} (they stay N/A): {@code out_time_us} is the
     * only value that advances, so recorders call this method. Defaults to {@link #onProgress(long, long)}.
     *
     * @param outTimeMicros output timestamp reached by this run in microseconds (may be -1 if unknown)
     */
    default void onProgress(long totalBytes, long frames, long outTimeMicros) {
        onProgress(totalBytes, frames);
    }
}
