package org.jrtsptostorage.storage;

import java.time.Instant;

/** A remote file as listed by a storage. {@code key} is relative to the storage root (no base path). */
public record RemoteFile(String key, long size, Instant lastModified) {
}
