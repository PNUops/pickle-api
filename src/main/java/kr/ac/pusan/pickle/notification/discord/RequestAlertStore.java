package kr.ac.pusan.pickle.notification.discord;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Candidate store, constructed explicitly only after its isolated schema is installed. */
public class RequestAlertStore {
    static final Duration CLAIM_LIMIT = Duration.ofMinutes(1);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public record Claim(UUID id, UUID owner, RequestAlertBinding binding, int attempts) { }

    private record Destination(long revision, boolean enabled, Instant pausedUntil,
                               UUID owner, Instant claimedAt) { }

    public RequestAlertStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
    }

    /** Shares the caller's business transaction, including its rollback. */
    public void enqueue(UUID requestId, RequestAlertBinding expected, Instant now) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Request alerts require the business transaction");
        }
        jdbc.update("""
                insert into discord_request_alert_outbox
                    (id, source_event_id, destination_alias, binding_revision, created_at, next_attempt_at)
                select ?, ?, alias, revision, ?, ? from discord_request_alert_destinations
                 where alias = ? and revision = ? and enabled
                on conflict (source_event_id, destination_alias) do nothing
                """, UUID.randomUUID(), requestId, time(now), time(now), expected.alias(), expected.revision());
    }

    public Optional<Claim> claim(RequestAlertBinding expected, Instant now) {
        return shortTransaction(() -> {
            Destination destination = destination(expected.alias());
            if (destination == null) return Optional.empty();
            if (destination.owner() != null) {
                if (destination.claimedAt().plus(CLAIM_LIMIT).isAfter(now)) return Optional.empty();
                jdbc.update("""
                        update discord_request_alert_outbox set state = 'UNCERTAIN', outcome_code = 'CLAIM_INTERRUPTED',
                            completed_at = ?, claim_owner = null, claimed_at = null
                         where destination_alias = ? and state = 'CLAIMED' and claim_owner = ?
                        """, time(now), expected.alias(), destination.owner());
                release(expected.alias(), destination.owner());
            }
            if (!destination.enabled() || destination.revision() != expected.revision()
                    || destination.pausedUntil() != null && destination.pausedUntil().isAfter(now)) {
                return Optional.empty();
            }
            List<Claim> rows = jdbc.query("""
                    select id, attempts from discord_request_alert_outbox
                     where destination_alias = ? and binding_revision = ? and state = 'PENDING'
                       and next_attempt_at <= ? order by created_at, id limit 1 for update skip locked
                    """, (rs, index) -> new Claim(rs.getObject("id", UUID.class), UUID.randomUUID(),
                        expected, rs.getInt("attempts") + 1), expected.alias(), expected.revision(), time(now));
            if (rows.isEmpty()) return Optional.empty();
            Claim claim = rows.getFirst();
            int won = jdbc.update("""
                    update discord_request_alert_outbox set state = 'CLAIMED', claim_owner = ?, claimed_at = ?,
                        attempts = attempts + 1 where id = ? and state = 'PENDING' and attempts = ?
                    """, claim.owner(), time(now), claim.id(), claim.attempts() - 1);
            if (won != 1) return Optional.empty();
            jdbc.update("""
                    update discord_request_alert_destinations set claim_owner = ?, claimed_at = ? where alias = ?
                    """, claim.owner(), time(now), expected.alias());
            return Optional.of(claim);
        });
    }

    /** Called after transport preflight, before any message POST bytes leave the process. */
    public boolean permitted(Claim claim, RequestAlertBinding expected, Instant now) {
        return shortTransaction(() -> {
            Destination destination = destination(expected.alias());
            if (destination == null || !claim.binding().equals(expected)
                    || !destination.enabled() || destination.revision() != expected.revision()
                    || !claim.owner().equals(destination.owner())
                    || !destination.claimedAt().plus(CLAIM_LIMIT).isAfter(now)
                    || destination.pausedUntil() != null && destination.pausedUntil().isAfter(now)) return false;
            return jdbc.queryForObject("""
                    select count(*) from discord_request_alert_outbox
                     where id = ? and state = 'CLAIMED' and claim_owner = ? and binding_revision = ?
                    """, Integer.class, claim.id(), claim.owner(), expected.revision()) == 1;
        });
    }

    public void finish(Claim claim, RequestAlertTransport.Outcome outcome, Instant now) {
        shortTransaction(() -> {
            Destination destination = destination(claim.binding().alias());
            if (destination == null || !claim.owner().equals(destination.owner())) return null;
            String state;
            Instant next = now;
            int attempts = claim.attempts();
            switch (outcome.kind()) {
                case ACCEPTED -> state = "SENT";
                case RATE_LIMITED, PRECHECK_RATE_LIMITED -> {
                    state = "PENDING";
                    attempts--;
                    next = now.plus(outcome.retryAfter());
                    jdbc.update("""
                            update discord_request_alert_destinations
                               set paused_until = greatest(coalesce(paused_until, ?), ?) where alias = ?
                            """, time(next), time(next), claim.binding().alias());
                }
                case NOT_SENT, PRECHECK_UNAVAILABLE -> {
                    state = attempts >= 3 ? "FAILED" : "PENDING";
                    next = now.plus(attempts == 1 ? Duration.ofMinutes(1) : Duration.ofMinutes(5));
                }
                case REJECTED, PRECHECK_REJECTED -> state = "FAILED";
                case REVOKED -> state = "HELD";
                case UNCERTAIN -> state = "UNCERTAIN";
                default -> throw new IllegalArgumentException("Unsupported request alert outcome");
            }
            jdbc.update("""
                    update discord_request_alert_outbox set state = ?, outcome_code = ?, message_id = ?,
                        attempts = ?, next_attempt_at = ?, rate_limit_count = rate_limit_count + ?,
                        completed_at = ?, claim_owner = null, claimed_at = null
                     where id = ? and state = 'CLAIMED' and claim_owner = ?
                    """, state, outcome.kind().name(), outcome.messageId(), attempts, time(next),
                    outcome.kind() == RequestAlertTransport.Kind.RATE_LIMITED
                        || outcome.kind() == RequestAlertTransport.Kind.PRECHECK_RATE_LIMITED ? 1 : 0,
                    "PENDING".equals(state) ? null : time(now), claim.id(), claim.owner());
            release(claim.binding().alias(), claim.owner());
            return null;
        });
    }

    private Destination destination(String alias) {
        return jdbc.query("""
                select revision, enabled, paused_until, claim_owner, claimed_at
                  from discord_request_alert_destinations where alias = ? for update
                """, (rs, index) -> new Destination(rs.getLong("revision"), rs.getBoolean("enabled"),
                    instant(rs.getTimestamp("paused_until")), rs.getObject("claim_owner", UUID.class),
                    instant(rs.getTimestamp("claimed_at"))), alias).stream().findFirst().orElse(null);
    }

    private void release(String alias, UUID owner) {
        jdbc.update("""
                update discord_request_alert_destinations set claim_owner = null, claimed_at = null
                 where alias = ? and claim_owner = ?
                """, alias, owner);
    }

    private <T> T shortTransaction(Supplier<T> action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Request alert delivery requires a separate transaction");
        }
        return transactions.execute(status -> action.get());
    }

    private static Timestamp time(Instant value) { return Timestamp.from(value); }
    private static Instant instant(Timestamp value) { return value == null ? null : value.toInstant(); }
}
