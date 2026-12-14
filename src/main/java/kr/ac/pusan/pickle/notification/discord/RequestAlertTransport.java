package kr.ac.pusan.pickle.notification.discord;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/** The transport is assembled only by an explicitly enabled destination configuration. */
@FunctionalInterface
public interface RequestAlertTransport {
    /**
     * An adapter must check admission after preflight, immediately before sending message bytes.
     * False admission must return REVOKED without a message POST. An adapter must
     * bind its credential to expected, use wait=true/no mentions, and bound total
     * I/O to 15 seconds, below the durable destination claim's one-minute expiry.
     */
    Outcome send(RequestAlertBinding expected, String content, BooleanSupplier admission);

    enum Kind {
        ACCEPTED, RATE_LIMITED, REJECTED, NOT_SENT, UNCERTAIN, REVOKED,
        PRECHECK_REJECTED, PRECHECK_UNAVAILABLE, PRECHECK_RATE_LIMITED
    }

    record Outcome(Kind kind, String messageId, Duration retryAfter) {
        public Outcome {
            if (kind == null || (kind == Kind.ACCEPTED
                    ? messageId == null || !messageId.matches("[0-9]{16,22}") : messageId != null)
                    || (kind == Kind.RATE_LIMITED || kind == Kind.PRECHECK_RATE_LIMITED ? retryAfter == null || retryAfter.isNegative()
                        || retryAfter.isZero() || retryAfter.compareTo(Duration.ofDays(7)) > 0
                        : retryAfter != null)) {
                throw new IllegalArgumentException("Invalid request alert outcome");
            }
        }

        public static Outcome accepted(String id) { return new Outcome(Kind.ACCEPTED, id, null); }
        public static Outcome rateLimited(Duration delay) { return new Outcome(Kind.RATE_LIMITED, null, delay); }
        public static Outcome precheckRateLimited(Duration delay) { return new Outcome(Kind.PRECHECK_RATE_LIMITED, null, delay); }
        public static Outcome of(Kind kind) { return new Outcome(kind, null, null); }
    }
}
