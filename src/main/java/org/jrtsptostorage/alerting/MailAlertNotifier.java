package org.jrtsptostorage.alerting;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.jrtsptostorage.config.AlertingProperties;
import org.jrtsptostorage.util.ClockConfiguration;
import org.jrtsptostorage.util.RtspUrls;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

import lombok.extern.log4j.Log4j2;

/**
 * Sends alerts as French plain-text e-mails through {@link JavaMailSender} ({@code spring.mail.*}). Sending runs
 * on a dedicated virtual thread, one mail at a time; failures are logged and never propagate. Every text is
 * passed through {@link RtspUrls#mask}.
 */
@Log4j2
@Component
public class MailAlertNotifier implements AlertNotifier, DisposableBean {

    static final String SUBJECT_PREFIX = "[jRtsp] ";
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("EEEE d MMMM yyyy 'à' HH:mm:ss", Locale.FRANCE)
                    .withZone(ClockConfiguration.ZONE);

    private final ObjectProvider<JavaMailSender> mailSender;
    private final AlertingProperties properties;
    private final ExecutorService sender =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("alert-mail").factory());
    private volatile String hostName;

    public MailAlertNotifier(ObjectProvider<JavaMailSender> mailSender, AlertingProperties properties) {
        this.mailSender = mailSender;
        this.properties = properties;
    }

    @Override
    public void notify(Alert alert) {
        try {
            sender.execute(() -> send(alert));
        } catch (RejectedExecutionException e) {
            log.warn("Alert {} not sent (shutting down): {}", alert.type(), RtspUrls.mask(alert.title()));
        }
    }

    private void send(Alert alert) {
        try {
            JavaMailSender javaMailSender = mailSender.getIfAvailable();
            if (javaMailSender == null) {
                log.warn("No mail sender configured, alert {} not sent: {}", alert.type(),
                        RtspUrls.mask(alert.title()));
                return;
            }
            if (properties.to().isEmpty()) {
                log.warn("alerting.to is empty, alert {} not sent: {}", alert.type(), RtspUrls.mask(alert.title()));
                return;
            }
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(properties.from());
            message.setTo(properties.to().toArray(String[]::new));
            message.setSubject(subject(alert));
            message.setText(body(alert, hostName()));
            javaMailSender.send(message);
            log.info("Alert {} sent: {}", alert.type(), message.getSubject());
        } catch (RuntimeException e) {
            log.error("Could not send alert {} ({}): {}", alert.type(), RtspUrls.mask(alert.title()),
                    RtspUrls.mask(e.getMessage()));
        }
    }

    static String subject(Alert alert) {
        return SUBJECT_PREFIX + RtspUrls.mask(alert.title());
    }

    static String body(Alert alert, String host) {
        StringBuilder sb = new StringBuilder();
        sb.append(RtspUrls.mask(alert.title())).append("\n\n");
        sb.append("Date : ").append(TIMESTAMP.format(alert.at())).append(" (heure de Paris)\n");
        sb.append("Machine : ").append(host).append('\n');
        if (alert.details() != null && !alert.details().isBlank()) {
            sb.append("\n").append(RtspUrls.mask(alert.details())).append('\n');
        }
        if (alert.lastError() != null && !alert.lastError().isBlank()) {
            sb.append("\nDernière erreur :\n").append(RtspUrls.mask(alert.lastError())).append('\n');
        }
        sb.append("\n-- \njRtspToStorage (").append(alert.type()).append(")\n");
        return sb.toString();
    }

    private String hostName() {
        String name = hostName;
        if (name == null) {
            try {
                name = InetAddress.getLocalHost().getHostName();
            } catch (UnknownHostException | RuntimeException e) {
                String env = System.getenv("HOSTNAME");
                name = env != null && !env.isBlank() ? env : "inconnue";
            }
            hostName = name;
        }
        return name;
    }

    /** Lets queued alerts (e.g. raised during shutdown) go out, within a few seconds. */
    @Override
    public void destroy() {
        sender.shutdown();
        try {
            if (!sender.awaitTermination(5, TimeUnit.SECONDS)) {
                sender.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sender.shutdownNow();
        }
    }
}
