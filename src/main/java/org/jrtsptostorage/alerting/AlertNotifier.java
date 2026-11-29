package org.jrtsptostorage.alerting;

/** Delivers alerts. Implementations must be asynchronous and never throw. */
@FunctionalInterface
public interface AlertNotifier {

    void notify(Alert alert);
}
