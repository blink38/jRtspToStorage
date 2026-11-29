package org.jrtsptostorage.recording;

import java.nio.file.Path;
import java.util.Optional;

/** Read-only view of recording, for the scanner, the live streamer and alerting. */
public interface RecordingStatus {

    CameraState state(String camera);

    /** True while an ffmpeg process is running for this camera. */
    boolean isRecording(String camera);

    /** The segment ffmpeg is currently writing for this camera, if any. */
    Optional<Path> activeSegment(String camera);
}
