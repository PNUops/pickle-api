package kr.ac.pusan.pickle.notification.discord;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Explicitly enabled assembly input; no credential loader or recurring job. */
public final class RequestAlertCandidate {
    private final boolean enabled;
    private final RequestAlertStore store;
    private final RequestAlertBinding binding;
    private final Supplier<Instant> now;

    public RequestAlertCandidate(boolean enabled, RequestAlertStore store,
            RequestAlertBinding binding, Supplier<Instant> now) {
        this.enabled = enabled;
        this.store = Objects.requireNonNull(store);
        this.binding = Objects.requireNonNull(binding);
        this.now = Objects.requireNonNull(now);
    }

    public void submitted(UUID requestId) {
        if (!enabled) return;
        store.enqueue(requestId, binding, now.get());
    }
}
