package org.jrtsptostorage.config;

/**
 * {@link org.springframework.context.SmartLifecycle} phases. Higher phases start last and stop first:
 * recording stops (segments finalised), then uploads are drained, then the RAM buffer is evacuated to disk.
 */
public final class LifecyclePhases {

    /** BufferManager: stopped last; moves segments still in the RAM buffer (tmpfs) to the disk spool. */
    public static final int BUFFER = 500;

    /** UploadService / LiveSshStreamer: started before recording, stopped after it (drain + evacuation). */
    public static final int UPLOAD = 1_000;

    /**
     * SegmentScanner: started after uploads, stopped after recording but before the upload drain, so its final
     * scan submits the segments finalised by the recording shutdown.
     */
    public static final int SCANNER = UPLOAD + 1;

    /** RecordingManager: started last, stopped first. */
    public static final int RECORDING = 2_000;

    private LifecyclePhases() {
    }
}
