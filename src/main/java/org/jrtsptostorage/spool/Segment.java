package org.jrtsptostorage.spool;

import java.nio.file.Path;
import org.jrtsptostorage.util.SegmentName;

/**
 * A finished segment. Identity is the {@link SegmentName}; {@code path} is where it was seen and may become
 * stale if the segment is moved from the RAM buffer to the disk spool — use {@link UploadStateStore#locate}.
 */
public record Segment(SegmentName name, Path path) {

    public String camera() {
        return name.camera();
    }
}
