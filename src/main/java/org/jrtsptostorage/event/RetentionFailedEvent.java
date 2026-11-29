package org.jrtsptostorage.event;

import java.time.Instant;

/** Published by RetentionService when a storage purge fails. {@code error} is already masked. */
public record RetentionFailedEvent(String storage, String error, Instant at) {
}
