package org.jrtsptostorage.spool;

/** Receives finished segments from the scanner. Implementations must be idempotent (resubmission is normal). */
@FunctionalInterface
public interface CompletedSegmentSink {

    void submit(Segment segment);
}
