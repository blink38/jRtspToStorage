package org.jrtsptostorage.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RtspUrlsTest {

    private static final String URL = "rtsp://192.168.0.94:554/h264/ch1/main/av_stream";

    @Test
    void withCredentialsInsertsUserAndPassword() {
        assertThat(RtspUrls.withCredentials(URL, "admin", "secret"))
                .isEqualTo("rtsp://admin:secret@192.168.0.94:554/h264/ch1/main/av_stream");
    }

    @Test
    void withCredentialsEncodesSpecialCharacters() {
        String result = RtspUrls.withCredentials(URL, "ad min", "p@ss:w/o%rd x+");
        assertThat(result).isEqualTo(
                "rtsp://ad%20min:p%40ss%3Aw%2Fo%25rd%20x%2B@192.168.0.94:554/h264/ch1/main/av_stream");
        // the result is a valid URI whose user info decodes back to the original credentials
        URI uri = URI.create(result);
        assertThat(uri.getHost()).isEqualTo("192.168.0.94");
        assertThat(uri.getPort()).isEqualTo(554);
        assertThat(uri.getRawUserInfo()).isEqualTo("ad%20min:p%40ss%3Aw%2Fo%25rd%20x%2B");
        String[] parts = uri.getRawUserInfo().split(":", 2);
        assertThat(URLDecoder.decode(parts[1], StandardCharsets.UTF_8)).isEqualTo("p@ss:w/o%rd x+");
    }

    @Test
    void withCredentialsWithoutUserReturnsUrlUnchanged() {
        assertThat(RtspUrls.withCredentials(URL, null, "secret")).isEqualTo(URL);
        assertThat(RtspUrls.withCredentials(URL, "", "secret")).isEqualTo(URL);
    }

    @Test
    void withCredentialsWithoutPasswordInsertsUserOnly() {
        assertThat(RtspUrls.withCredentials(URL, "admin", null)).isEqualTo("rtsp://admin@192.168.0.94:554/h264/ch1/main/av_stream");
        assertThat(RtspUrls.withCredentials(URL, "admin", "")).isEqualTo("rtsp://admin@192.168.0.94:554/h264/ch1/main/av_stream");
    }

    @Test
    void withCredentialsRejectsNonRtspUrl() {
        assertThatThrownBy(() -> RtspUrls.withCredentials("http://host/", "a", "b"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("b");
    }

    @Test
    void maskPlainUrl() {
        assertThat(RtspUrls.mask("rtsp://admin:secret@192.168.0.94:554/h264/ch1/main/av_stream"))
                .isEqualTo("rtsp://admin:***@192.168.0.94:554/h264/ch1/main/av_stream");
    }

    @Test
    void maskEncodedPassword() {
        String url = RtspUrls.withCredentials(URL, "admin", "p@ss:w/o%rd x");
        String masked = RtspUrls.mask(url);
        assertThat(masked).isEqualTo("rtsp://admin:***@192.168.0.94:554/h264/ch1/main/av_stream");
    }

    @Test
    void maskInsideArbitraryMessageWithSeveralUrls() {
        String message = "[rtsp @ 0x55] method DESCRIBE failed: 401 Unauthorized\n"
                + "rtsp://admin:secret1@192.168.0.94:554/a: Server returned 401; retry with "
                + "rtsp://user:s3cr%40t@10.0.0.1/b and http://u:pw@example.com/x, done";
        String masked = RtspUrls.mask(message);
        assertThat(masked)
                .contains("rtsp://admin:***@192.168.0.94:554/a")
                .contains("rtsp://user:***@10.0.0.1/b")
                .contains("http://u:***@example.com/x")
                .contains("401 Unauthorized")
                .doesNotContain("secret1", "s3cr%40t", "pw@");
    }

    @Test
    void maskAdjacentUrlsWithoutWhitespace() {
        assertThat(RtspUrls.mask("'rtsp://a:b1@h/x','rtsp://c:d2@h/y'"))
                .isEqualTo("'rtsp://a:***@h/x','rtsp://c:***@h/y'");
    }

    @Test
    void maskLeavesUrlsWithoutCredentialsUntouched() {
        String text = "Connection to " + URL + " failed: Connection refused";
        assertThat(RtspUrls.mask(text)).isEqualTo(text);
    }

    @Test
    void maskLeavesUserWithoutPasswordUntouched() {
        String text = "Opening rtsp://admin@192.168.0.94:554/h264 failed";
        assertThat(RtspUrls.mask(text)).isEqualTo(text);
    }

    @Test
    void maskPasswordContainingRawColon() {
        assertThat(RtspUrls.mask("rtsp://admin:pa:ss@h/x")).isEqualTo("rtsp://admin:***@h/x");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "no url here", "rtsp://", "Input #0, rtsp, from 'x'"})
    void maskWithoutUrlReturnsTextUnchanged(String text) {
        assertThat(RtspUrls.mask(text)).isEqualTo(text);
    }

    @Test
    void maskNullIsNull() {
        assertThat(RtspUrls.mask(null)).isNull();
    }
}
