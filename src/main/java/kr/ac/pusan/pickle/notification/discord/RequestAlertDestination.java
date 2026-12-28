package kr.ac.pusan.pickle.notification.discord;

import java.net.URI;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** An explicitly supplied destination. Neither credentials nor response bodies are printable. */
public final class RequestAlertDestination {
    private static final Pattern WEBHOOK = Pattern.compile(
            "https://discord\\.com/api/webhooks/([0-9]{16,22})/[A-Za-z0-9_-]{32,256}");
    private final RequestAlertBinding binding;
    private final URI uri;
    private final String webhookId;
    private final String channelId;
    private final @Nullable String guildId;

    public RequestAlertDestination(RequestAlertBinding binding, String webhook,
            String channelId, @Nullable String guildId) {
        try {
            this.binding = Objects.requireNonNull(binding);
            var match = WEBHOOK.matcher(Objects.requireNonNull(webhook));
            if (!match.matches() || !snowflake(channelId) || guildId != null && !snowflake(guildId)) {
                throw new IllegalArgumentException();
            }
            uri = URI.create(webhook);
            webhookId = match.group(1);
            this.channelId = channelId;
            this.guildId = guildId;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid request alert destination");
        }
    }

    static boolean snowflake(String value) { return value != null && value.matches("[0-9]{16,22}"); }
    RequestAlertBinding binding() { return binding; }
    URI uri() { return uri; }
    String webhookId() { return webhookId; }
    String channelId() { return channelId; }
    @Nullable String guildId() { return guildId; }

    @Override public String toString() { return "RequestAlertDestination[redacted]"; }
}
