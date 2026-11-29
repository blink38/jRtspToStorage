package org.jrtsptostorage.config;

/**
 * {@link org.springframework.context.SmartLifecycle} phases. Higher phases start last and stop first:
 * recording stops (segments finalised) before uploads are drained and the RAM buffer is evacuated.
 */
public final class LifecyclePhases {

    /** UploadService / LiveSshStreamer: started before recording, stopped after it (drain + evacuation). */
    public static final int UPLOAD = 1_000;

    /** RecordingManager: started last, stopped first. */
    public static final int RECORDING = 2_000;

    private LifecyclePhases() {
    }
}
