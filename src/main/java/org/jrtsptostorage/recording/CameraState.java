package org.jrtsptostorage.recording;

/** Recording state of a camera, exposed to alerting. */
public enum CameraState {
    /** ffmpeg runs and segments grow. */
    RECORDING,
    /** ffmpeg exited or stalled; a restart is scheduled (backoff). */
    RECONNECTING,
    /** Not recording for a sustained period (alerting applies {@code camera-offline-after}). */
    OFFLINE
}
