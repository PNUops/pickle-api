package kr.ac.pusan.pickle.notification.discord;

import java.util.Objects;

/** Typed explicit assembly input; there are no destination IDs or origin defaults. */
public record RequestAlertSettings(RequestAlertBinding binding, String consoleOrigin) {
    public RequestAlertSettings {
        Objects.requireNonNull(binding);
        new RequestAlertRenderer(consoleOrigin);
    }

    @Override public String toString() { return "RequestAlertSettings[redacted]"; }
}
