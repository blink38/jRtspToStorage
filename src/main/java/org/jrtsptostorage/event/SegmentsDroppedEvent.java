package org.jrtsptostorage.event;

import java.time.Instant;
import java.util.List;

/** Published when unsent segments are deleted because the disk spool exceeded its max size. */
public record SegmentsDroppedEvent(List<String> segmentNames, long freedBytes, Instant at) {
}
