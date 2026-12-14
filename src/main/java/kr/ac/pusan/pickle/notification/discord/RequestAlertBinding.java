package kr.ac.pusan.pickle.notification.discord;

/** A logical destination revision, never a webhook URL or channel credential. */
public record RequestAlertBinding(String alias, long revision) {
    public RequestAlertBinding {
        if (alias == null || !alias.matches("[a-z][a-z0-9-]{0,63}") || revision < 1) {
            throw new IllegalArgumentException("Invalid request alert binding");
        }
    }
}
