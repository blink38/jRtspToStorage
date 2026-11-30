package org.jrtsptostorage.it.support;

import com.icegreen.greenmail.junit5.GreenMailExtension;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** Alert e-mails received by GreenMail. */
public final class Mails {

    private Mails() {
    }

    /** A received alert: subject, decoded plain-text body and alert type (from the body signature). */
    public record Mail(String subject, String body, String type) {
    }

    public static List<Mail> received(GreenMailExtension mail) {
        return Arrays.stream(mail.getReceivedMessages()).map(Mails::toMail).toList();
    }

    public static List<Mail> ofType(GreenMailExtension mail, String type) {
        return received(mail).stream().filter(m -> type.equals(m.type())).toList();
    }

    private static Mail toMail(MimeMessage m) {
        try {
            String body = String.valueOf(m.getContent());
            String type = null;
            int i = body.lastIndexOf("jRtspToStorage (");
            if (i >= 0) {
                int end = body.indexOf(')', i);
                type = body.substring(i + "jRtspToStorage (".length(), end);
            }
            return new Mail(m.getSubject(), body, type);
        } catch (MessagingException | IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
