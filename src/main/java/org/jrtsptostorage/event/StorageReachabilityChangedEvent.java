package org.jrtsptostorage.event;

import java.time.Instant;

/**
 * Published by UploadService when a storage starts failing (first failure after success) or works again.
 * Alerting applies {@code storage-unreachable-after}. {@code lastError} is already masked.
 */
public record StorageReachabilityChangedEvent(String storage, boolean reachable, String lastError, Instant at) {
}
