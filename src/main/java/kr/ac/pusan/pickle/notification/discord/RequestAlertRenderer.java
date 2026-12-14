package kr.ac.pusan.pickle.notification.discord;

import java.net.URI;

/** Renders no source facts; the only variable is a separately validated console origin. */
public final class RequestAlertRenderer {
    public static final String TEXT = "새로운 신청이 있어요. 관리자 화면에서 확인해 주세요.";
    private final String content;

    public RequestAlertRenderer(String consoleOrigin) {
        try {
            URI uri = URI.create(consoleOrigin);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null
                    || !uri.getHost().matches("[a-z0-9]+(?:[.-][a-z0-9]+)*\\.[a-z]{2,63}")
                    || uri.getPort() != -1 || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
                throw new IllegalArgumentException();
            }
            content = TEXT + "\n" + "https://" + uri.getHost() + "/admin/requests";
        } catch (RuntimeException invalid) {
            // Input may contain credentials: neither its value nor its cause is retained.
            throw new IllegalArgumentException("Invalid request alert console origin");
        }
    }

    public String content() {
        return content;
    }
}
