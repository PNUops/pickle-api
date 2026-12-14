package kr.ac.pusan.pickle.notification.discord;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** One bounded dispatch step; deliberately has no Spring/JobRunr registration. */
public final class RequestAlertDispatcher {
    private final boolean enabled;
    private final RequestAlertStore store;
    private final RequestAlertBinding binding;
    private final RequestAlertRenderer renderer;
    private final RequestAlertTransport transport;
    private final Supplier<Instant> now;

    public RequestAlertDispatcher(boolean enabled, RequestAlertStore store, RequestAlertBinding binding,
            RequestAlertRenderer renderer, RequestAlertTransport transport, Supplier<Instant> now) {
        this.enabled = enabled;
        this.store = Objects.requireNonNull(store);
        this.binding = Objects.requireNonNull(binding);
        this.renderer = Objects.requireNonNull(renderer);
        this.transport = Objects.requireNonNull(transport);
        this.now = Objects.requireNonNull(now);
    }

    public void dispatchOne() {
        if (!enabled) return;
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Request alert dispatch must run outside a transaction");
        }
        var selected = store.claim(binding, now.get());
        if (selected.isEmpty()) return;
        var claim = selected.orElseThrow();
        RequestAlertTransport.Outcome result;
        AtomicBoolean admitted = new AtomicBoolean();
        try {
            result = transport.send(binding, renderer.content(), () -> {
                boolean allowed = store.permitted(claim, binding, now.get());
                admitted.set(allowed);
                return allowed;
            });
            if (result == null || !admitted.get() && switch (result.kind()) {
                case REVOKED, PRECHECK_REJECTED, PRECHECK_UNAVAILABLE, PRECHECK_RATE_LIMITED -> false;
                default -> true;
            }) {
                result = RequestAlertTransport.Outcome.of(RequestAlertTransport.Kind.UNCERTAIN);
            }
        } catch (RuntimeException failure) {
            // Exceptions can contain credentials or response bodies; retain only a fixed outcome.
            result = RequestAlertTransport.Outcome.of(RequestAlertTransport.Kind.UNCERTAIN);
        }
        try {
            store.finish(claim, result, now.get());
        } catch (RuntimeException resultNotSaved) {
            try {
                store.finish(claim, RequestAlertTransport.Outcome.of(RequestAlertTransport.Kind.UNCERTAIN), now.get());
            } catch (RuntimeException unavailableStore) {
                // The durable claim later expires as UNCERTAIN; it is never reclaimed for sending.
            }
        }
    }
}
