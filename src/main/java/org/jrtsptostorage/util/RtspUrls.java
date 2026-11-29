package org.jrtsptostorage.util;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** RTSP URL helpers: credential injection for ffmpeg and masking for logs / e-mails. */
public final class RtspUrls {

    private static final String SCHEME = "rtsp://";
    /** {@code scheme://user:password@} in any text; the password part is replaced. */
    private static final Pattern CREDENTIALS = Pattern.compile("([a-zA-Z][a-zA-Z0-9+.-]*://)([^:@/\\s]*):([^@\\s]*)@");

    private RtspUrls() {
    }

    /**
     * Returns {@code url} with URL-encoded credentials inserted ({@code rtsp://user:pass@host/...}). The result
     * contains the password: pass it to ffmpeg only, never log it.
     */
    public static String withCredentials(String url, String user, String password) {
        if (!url.startsWith(SCHEME)) {
            throw new IllegalArgumentException("Not an rtsp:// URL");
        }
        if (user == null || user.isEmpty()) {
            return url;
        }
        String userInfo = encode(user) + (password == null || password.isEmpty() ? "" : ":" + encode(password));
        return SCHEME + userInfo + "@" + url.substring(SCHEME.length());
    }

    /** Masks passwords of every URL found in {@code text}: {@code rtsp://admin:***@192.168.0.94:554/...}. */
    public static String mask(String text) {
        if (text == null) {
            return null;
        }
        return CREDENTIALS.matcher(text).replaceAll("$1$2:***@");
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
