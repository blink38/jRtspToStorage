package org.jrtsptostorage.alerting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.jrtsptostorage.config.AlertingProperties;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

class MailAlertNotifierTest {

    private static final Instant AT = Instant.parse("2026-11-29T17:45:00Z"); // 18:45 in Paris

    private final JavaMailSender mailSender = mock(JavaMailSender.class);
    private MailAlertNotifier notifier;

    @AfterEach
    void tearDown() {
        if (notifier != null) {
            notifier.destroy();
        }
    }

    @SuppressWarnings("unchecked")
    private MailAlertNotifier notifier(JavaMailSender sender, AlertingProperties props) {
        ObjectProvider<JavaMailSender> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sender);
        notifier = new MailAlertNotifier(provider, props);
        return notifier;
    }

    private static Alert alert(String title, String details, String lastError) {
        return new Alert(AlertType.CAMERA_OFFLINE, "salon", title, details, lastError, AT);
    }

    private SimpleMailMessage sentMessage() {
        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender, timeout(5_000)).send(captor.capture());
        return captor.getValue();
    }

    @Test
    void sendsAPlainTextMailWithSubjectPrefix() {
        notifier(mailSender, TestProps.alerting()).notify(alert("Caméra salon hors ligne depuis 5 min",
                "La caméra salon n'enregistre plus.", "Connection refused"));
        SimpleMailMessage message = sentMessage();
        assertThat(message.getFrom()).isEqualTo("jrtsp@maison.local");
        assertThat(message.getTo()).containsExactly("owner@example.com");
        assertThat(message.getSubject()).isEqualTo("[jRtsp] Caméra salon hors ligne depuis 5 min");
        assertThat(message.getText())
                .startsWith("Caméra salon hors ligne depuis 5 min\n\n")
                .contains("Date : dimanche 29 novembre 2026 à 18:45:00 (heure de Paris)")
                .contains("Machine : ")
                .contains("La caméra salon n'enregistre plus.")
                .contains("Dernière erreur :\nConnection refused")
                .endsWith("jRtspToStorage (CAMERA_OFFLINE)\n");
    }

    @Test
    void passwordsNeverAppearInSubjectOrBody() {
        Alert alert = alert("Caméra rtsp://admin:secret@192.168.0.94/h264 hors ligne",
                "URL rtsp://admin:secret@192.168.0.94:554/h264", "rtsp://admin:s%40cret@192.168.0.94: 401");
        assertThat(MailAlertNotifier.subject(alert)).isEqualTo("[jRtsp] Caméra rtsp://admin:***@192.168.0.94/h264 hors ligne");
        String body = MailAlertNotifier.body(alert, "pi");
        assertThat(body).doesNotContain("secret", "s%40cret").contains("rtsp://admin:***@192.168.0.94:554/h264");

        notifier(mailSender, TestProps.alerting()).notify(alert);
        SimpleMailMessage message = sentMessage();
        assertThat(message.getSubject() + message.getText()).doesNotContain("secret", "s%40cret");
    }

    @Test
    void bodyWithoutDetailsOrError() {
        String body = MailAlertNotifier.body(new Alert(AlertType.DAEMON_STARTED, null, "Démarrage", " ", null, AT),
                "raspberrypi");
        assertThat(body).isEqualTo("Démarrage\n\nDate : dimanche 29 novembre 2026 à 18:45:00 (heure de Paris)\n"
                + "Machine : raspberrypi\n\n-- \njRtspToStorage (DAEMON_STARTED)\n");
    }

    @Test
    void smtpFailureNeverPropagatesAndLaterAlertsAreStillSent() {
        doThrow(new MailSendException("Connection refused: smtp.example.com"))
                .doNothing()
                .when(mailSender).send(any(SimpleMailMessage.class));
        MailAlertNotifier n = notifier(mailSender, TestProps.alerting());
        assertThatCode(() -> n.notify(alert("first", null, null))).doesNotThrowAnyException();
        n.notify(alert("second", null, null));
        verify(mailSender, timeout(5_000).times(2)).send(any(SimpleMailMessage.class));
    }

    @Test
    void noMailSenderConfigured() {
        MailAlertNotifier n = notifier(null, TestProps.alerting());
        assertThatCode(() -> n.notify(alert("x", null, null))).doesNotThrowAnyException();
        n.destroy();
    }

    @Test
    void noRecipientNoMail() {
        AlertingProperties noRecipient = new AlertingProperties(true, "jrtsp@localhost", List.of(),
                Duration.ofMinutes(5), Duration.ofMinutes(15), 80, Duration.ofHours(6), true, true);
        MailAlertNotifier n = notifier(mailSender, noRecipient);
        n.notify(alert("x", null, null));
        n.destroy(); // waits for the queued alert
        verify(mailSender, never()).send(any(SimpleMailMessage.class));
    }

    @Test
    void notifyAfterDestroyIsIgnored() {
        MailAlertNotifier n = notifier(mailSender, TestProps.alerting());
        n.destroy();
        assertThatCode(() -> n.notify(alert("late", null, null))).doesNotThrowAnyException();
        verify(mailSender, never()).send(any(SimpleMailMessage.class));
    }

    @Test
    void destroyLetsQueuedAlertsGoOut() {
        MailAlertNotifier n = notifier(mailSender, TestProps.alerting());
        for (int i = 0; i < 3; i++) {
            n.notify(alert("alert " + i, null, null));
        }
        n.destroy();
        verify(mailSender, times(3)).send(any(SimpleMailMessage.class));
    }

    @Test
    void notifyReturnsImmediatelyEvenWhenSmtpIsSlow() {
        org.mockito.Mockito.doAnswer(inv -> {
            Thread.sleep(500);
            throw new MailSendException("timeout");
        }).when(mailSender).send(any(SimpleMailMessage.class));
        MailAlertNotifier n = notifier(mailSender, TestProps.alerting());
        long start = System.nanoTime();
        n.notify(alert("x", null, null));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(300));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(mailSender).send(any(SimpleMailMessage.class)));
    }
}
