package org.jrtsptostorage.recording;

import java.nio.file.Path;
import java.time.Duration;

/**
 * One ffmpeg run for one camera.
 *
 * @param camera          camera name (also the segment file prefix)
 * @param rtspUrl         camera URL without credentials
 * @param user            RTSP user (may be null)
 * @param password        RTSP password (may be null) — never log it
 * @param outputDirectory directory receiving {@code <camera>_yyyyMMdd_HHmmss.mkv} segments
 * @param segmentDuration segment length
 */
public record RecordingRequest(
        String camera,
        String rtspUrl,
        String user,
        String password,
        Path outputDirectory,
        Duration segmentDuration) {

    @Override
    public String toString() {
        return "RecordingRequest[camera=" + camera + ", rtspUrl=" + rtspUrl + ", user=" + user
                + ", outputDirectory=" + outputDirectory + ", segmentDuration=" + segmentDuration + "]";
    }
}
