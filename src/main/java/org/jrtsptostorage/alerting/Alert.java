package org.jrtsptostorage.alerting;

import java.time.Instant;

/**
 * One alert to notify.
 *
 * @param type      alert type
 * @param subject   camera or storage concerned ({@code null} for global alerts); part of the throttling key
 * @param title     short French summary, used as e-mail subject (after the {@code [jRtsp]} prefix)
 * @param details   French plain-text details (may be {@code null})
 * @param lastError last error message (may be {@code null})
 * @param at        when the alert was raised
 */
public record Alert(AlertType type, String subject, String title, String details, String lastError, Instant at) {
}
