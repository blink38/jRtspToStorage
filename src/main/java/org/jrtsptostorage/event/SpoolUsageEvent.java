package org.jrtsptostorage.event;

import java.time.Instant;

/** Published periodically by the spool manager with the disk spool occupancy. */
public record SpoolUsageEvent(long usedBytes, long maxBytes, Instant at) {

    public int usagePercent() {
        return maxBytes <= 0 ? 0 : (int) Math.min(100, usedBytes * 100 / maxBytes);
    }
}
