package org.jrtsptostorage.it;

import com.icegreen.greenmail.junit5.GreenMailExtension;
import com.icegreen.greenmail.util.ServerSetupTest;
import java.util.List;
import org.jrtsptostorage.it.support.FakeCamera;
import org.jrtsptostorage.it.support.Mails;
import org.jrtsptostorage.it.support.Tools;
import org.jrtsptostorage.it.support.UploadServiceBugWorkaround;
import org.jrtsptostorage.it.support.VirtualThreadPinningWorkaround;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the real daemon ({@code @SpringBootTest}, no mocks) against Testcontainers infrastructure. Each subclass gets
 * its own application context (closed after the class, so recordings of one class never run during another), its
 * own GreenMail SMTP server and its own buffer/spool directories.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        // see UploadServiceBugWorkaround: needed until UploadService can be instantiated by Spring
        properties = "spring.main.allow-bean-definition-overriding=true")
@Import(UploadServiceBugWorkaround.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
@Testcontainers(disabledWithoutDocker = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
abstract class AbstractDaemonIT {

    static {
        VirtualThreadPinningWorkaround.apply();
    }

    @RegisterExtension
    static final GreenMailExtension MAIL = new GreenMailExtension(ServerSetupTest.SMTP.dynamicPort())
            .withPerMethodLifecycle(false);

    @BeforeAll
    static void requireTools() {
        assumeTrue(Tools.available("ffmpeg") && Tools.available("ffprobe"), "ffmpeg/ffprobe not installed");
        assumeTrue(Tools.available("ssh-keygen"), "ssh-keygen not installed");
    }

    /** The camera password must never appear, raw or URL-encoded, in the logs. */
    static void assertNoPasswordIn(CapturedOutput output) {
        assertThat(output.getAll())
                .isNotBlank()
                .doesNotContain(FakeCamera.PASSWORD)
                .doesNotContain(FakeCamera.PASSWORD_URL_ENCODED);
    }

    /** No secret in any received e-mail. */
    static void assertNoPasswordInMails() {
        List<Mails.Mail> mails = Mails.received(MAIL);
        for (Mails.Mail m : mails) {
            assertThat(m.subject() + "\n" + m.body())
                    .doesNotContain(FakeCamera.PASSWORD)
                    .doesNotContain(FakeCamera.PASSWORD_URL_ENCODED);
        }
    }
}
