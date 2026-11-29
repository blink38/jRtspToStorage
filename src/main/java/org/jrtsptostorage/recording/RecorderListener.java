package org.jrtsptostorage.recording;

/** Progress callbacks from a running recorder (used by the stall watchdog). */
@FunctionalInterface
public interface RecorderListener {

    /**
     * @param totalBytes bytes written so far by this run (may be -1 if unknown)
     * @param frames     frames processed so far by this run (may be -1 if unknown)
     */
    void onProgress(long totalBytes, long frames);
}
