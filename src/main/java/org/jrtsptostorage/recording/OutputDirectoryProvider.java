package org.jrtsptostorage.recording;

import java.nio.file.Path;

/**
 * Where ffmpeg must write a camera's segments (RAM buffer normally, disk spool in emergency mode). Implemented by
 * {@code spool.BufferManager}; supervisors poll {@link #outputDirectory} and restart ffmpeg at the next segment
 * boundary when it changes.
 */
public interface OutputDirectoryProvider {

    Path outputDirectory(String camera);

    /** ffmpeg reported "No space left on device" while writing this camera's segments. */
    void reportNoSpace(String camera);
}
