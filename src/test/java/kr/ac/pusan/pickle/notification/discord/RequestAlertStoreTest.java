package kr.ac.pusan.pickle.notification.discord;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Uses a throwaway local PostgreSQL; no Flyway, application context or remote connection. */
class RequestAlertStoreTest {
    private static EmbeddedPostgres postgres;
    private static DataSource source;
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private RequestAlertStore store;
    private RequestAlertBinding binding;
    private AtomicReference<Instant> now;

    @BeforeAll static void database() throws Exception {
        postgres = EmbeddedPostgres.start();
        source = postgres.getPostgresDatabase();
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V151__discord_request_alerts.sql")).execute(source);
    }

    @AfterAll static void closeDatabase() throws Exception { if (postgres != null) postgres.close(); }

    @BeforeEach void setup() {
        jdbc = new JdbcTemplate(source);
        jdbc.update("delete from discord_request_alert_outbox");
        jdbc.update("delete from discord_request_alert_destinations");
        var manager = new DataSourceTransactionManager(source);
        transactions = new TransactionTemplate(manager);
        store = new RequestAlertStore(jdbc, manager);
        binding = new RequestAlertBinding("synthetic-operations", 1);
        now = new AtomicReference<>(Instant.parse("2026-12-14T00:00:00Z"));
        jdbc.update("insert into discord_request_alert_destinations(alias, revision, enabled) values (?, 1, true)", binding.alias());
    }

    private void enqueue(UUID request) {
        transactions.executeWithoutResult(status -> store.enqueue(request, binding, now.get()));
    }

    private RequestAlertDispatcher dispatcher(RequestAlertTransport transport) {
        return new RequestAlertDispatcher(true, store, binding,
                new RequestAlertRenderer("https://console.example.com"), transport, now::get);
    }

    private RequestAlertTransport accepting(AtomicInteger sent) {
        return (expected, content, admission) -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (!admission.getAsBoolean()) return RequestAlertTransport.Outcome.of(RequestAlertTransport.Kind.REVOKED);
            sent.incrementAndGet();
            return RequestAlertTransport.Outcome.accepted("123456789012345678");
        };
    }

    private String state() { return jdbc.queryForObject("select state from discord_request_alert_outbox", String.class); }

    private void terminal(String expected) {
        assertThat(state()).isEqualTo(expected);
        assertThat(jdbc.queryForObject("select completed_at from discord_request_alert_outbox", java.sql.Timestamp.class).toInstant())
                .isEqualTo(now.get());
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox where claim_owner is not null or claimed_at is not null", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_destinations where claim_owner is not null or claimed_at is not null", Integer.class)).isZero();
    }

    @Test void publicationJoinsBusinessRollbackAndUniqueSourceIdentity() {
        UUID request = UUID.randomUUID();
        transactions.executeWithoutResult(status -> {
            store.enqueue(request, binding, now.get());
            assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isOne();
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isZero();
        enqueue(request);
        enqueue(request);
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isOne();
        assertThatThrownBy(() -> store.enqueue(UUID.randomUUID(), binding, now.get())).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForList("select column_name from information_schema.columns where table_name='discord_request_alert_outbox'", String.class))
                .doesNotContain("body", "payload", "email", "name", "purpose", "org_id", "workspace_id", "request_type");
    }

    @Test void publicationWithDisabledOrChangedBindingDoesNotCreateRows() {
        jdbc.update("update discord_request_alert_destinations set enabled=false");
        enqueue(UUID.randomUUID());
        jdbc.update("update discord_request_alert_destinations set enabled=true, revision=2");
        enqueue(UUID.randomUUID());
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isZero();
    }

    @Test void concurrentWorkersClaimOnlyOneAndNeverHoldTransactionDuringIo() throws Exception {
        enqueue(UUID.randomUUID());
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sent = new AtomicInteger();
        RequestAlertTransport transport = (expected, content, admission) -> {
            assertThat(admission.getAsBoolean()).isTrue();
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            sent.incrementAndGet(); started.countDown();
            try { assertThat(release.await(5, TimeUnit.SECONDS)).isTrue(); }
            catch (InterruptedException error) { throw new AssertionError(error); }
            return RequestAlertTransport.Outcome.accepted("123456789012345678");
        };
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> dispatcher(transport).dispatchOne());
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                threads.submit(() -> dispatcher(accepting(sent)).dispatchOne()).get(5, TimeUnit.SECONDS);
            } finally { release.countDown(); }
            first.get(5, TimeUnit.SECONDS);
        }
        assertThat(sent).hasValue(1);
        assertThat(state()).isEqualTo("SENT");
        dispatcher(accepting(sent)).dispatchOne();
        assertThat(sent).hasValue(1);
    }

    @Test void destinationLeaseSerializesDifferentMessagesAcrossWorkers() {
        enqueue(UUID.randomUUID()); enqueue(UUID.randomUUID());
        var first = store.claim(binding, now.get()).orElseThrow();
        assertThat(store.claim(binding, now.get())).isEmpty();
        store.finish(first, RequestAlertTransport.Outcome.of(RequestAlertTransport.Kind.UNCERTAIN), now.get());
        assertThat(store.claim(binding, now.get())).isPresent();
    }

    @Test void rateLimitPausesAllRowsDurablyWithoutConsumingFailureBudget() {
        enqueue(UUID.randomUUID()); enqueue(UUID.randomUUID());
        var attempts = new AtomicInteger();
        RequestAlertTransport limited = (expected, content, admission) -> {
            assertThat(admission.getAsBoolean()).isTrue(); attempts.incrementAndGet();
            return RequestAlertTransport.Outcome.rateLimited(Duration.ofSeconds(90));
        };
        dispatcher(limited).dispatchOne();
        dispatcher(limited).dispatchOne();
        assertThat(attempts).hasValue(1);
        assertThat(jdbc.queryForObject("select max(attempts) from discord_request_alert_outbox", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox where completed_at is not null or claim_owner is not null or claimed_at is not null", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_destinations where claim_owner is not null", Integer.class)).isZero();
        now.set(now.get().plusSeconds(89));
        dispatcher(limited).dispatchOne();
        assertThat(attempts).hasValue(1);
        now.set(now.get().plusSeconds(1));
        dispatcher(limited).dispatchOne();
        assertThat(attempts).hasValue(2);
    }

    @Test void bindingIsRecheckedAfterWaitAndRevocationPreventsBytes() {
        enqueue(UUID.randomUUID());
        var sent = new AtomicInteger();
        dispatcher((expected, content, admission) -> {
            // A fake transport's pacing wait ends after an operator changes its binding.
            jdbc.update("update discord_request_alert_destinations set revision=2, enabled=false");
            return accepting(sent).send(expected, content, admission);
        }).dispatchOne();
        assertThat(sent).hasValue(0);
        assertThat(state()).isEqualTo("HELD");
    }

    @Test void rateLimitThenRevocationNeverResumesSubmission() {
        enqueue(UUID.randomUUID());
        dispatcher((expected, content, admission) -> {
            assertThat(admission.getAsBoolean()).isTrue();
            return RequestAlertTransport.Outcome.rateLimited(Duration.ofSeconds(10));
        }).dispatchOne();
        jdbc.update("update discord_request_alert_destinations set enabled=false");
        now.set(now.get().plusSeconds(11));
        var sent = new AtomicInteger();
        dispatcher(accepting(sent)).dispatchOne();
        assertThat(sent).hasValue(0);
        assertThat(state()).isEqualTo("PENDING");
    }

    @Test void uncertainOutcomesNeverReplayAndPermanentRejectionsStayFailed() {
        for (var kind : new RequestAlertTransport.Kind[]{RequestAlertTransport.Kind.UNCERTAIN, RequestAlertTransport.Kind.REJECTED}) {
            jdbc.update("delete from discord_request_alert_outbox");
            enqueue(UUID.randomUUID());
            dispatcher((expected, content, admission) -> {
                assertThat(admission.getAsBoolean()).isTrue(); return RequestAlertTransport.Outcome.of(kind);
            }).dispatchOne();
            assertThat(state()).isEqualTo(kind == RequestAlertTransport.Kind.REJECTED ? "FAILED" : "UNCERTAIN");
            var sent = new AtomicInteger();
            now.set(now.get().plusSeconds(3600)); dispatcher(accepting(sent)).dispatchOne();
            assertThat(sent).hasValue(0);
        }
    }

    @Test void provenNonSubmissionHasBoundedRetriesWithIndependentBackoff() {
        enqueue(UUID.randomUUID());
        var calls = new AtomicInteger();
        RequestAlertTransport notSent = (expected, content, admission) -> {
            assertThat(admission.getAsBoolean()).isTrue(); calls.incrementAndGet();
            return RequestAlertTransport.Outcome.of(RequestAlertTransport.Kind.NOT_SENT);
        };
        dispatcher(notSent).dispatchOne(); dispatcher(notSent).dispatchOne();
        assertThat(calls).hasValue(1);
        assertThat(jdbc.queryForObject("select completed_at from discord_request_alert_outbox", java.sql.Timestamp.class)).isNull();
        now.set(now.get().plusSeconds(60)); dispatcher(notSent).dispatchOne();
        assertThat(jdbc.queryForObject("select completed_at from discord_request_alert_outbox", java.sql.Timestamp.class)).isNull();
        now.set(now.get().plusSeconds(300)); dispatcher(notSent).dispatchOne();
        terminal("FAILED"); assertThat(calls).hasValue(3);
    }

    @Test void interruptedClaimBecomesUncertainAfterRestartAndIsNeverReclaimed() {
        enqueue(UUID.randomUUID());
        store.claim(binding, now.get()).orElseThrow();
        now.set(now.get().plusSeconds(61));
        var sent = new AtomicInteger(); dispatcher(accepting(sent)).dispatchOne();
        terminal("UNCERTAIN"); assertThat(sent).hasValue(0);
    }

    @Test void acknowledgementFollowedByFailedOutcomeWriteNeverResends() {
        enqueue(UUID.randomUUID());
        jdbc.execute("""
                create function reject_synthetic_ack() returns trigger language plpgsql as $$
                begin if new.state='SENT' then raise exception 'synthetic ack persistence failure'; end if;
                return new; end $$
                """);
        jdbc.execute("create trigger synthetic_ack before update on discord_request_alert_outbox for each row execute function reject_synthetic_ack()");
        var sent = new AtomicInteger();
        try {
            dispatcher(accepting(sent)).dispatchOne();
            assertThat(state()).isEqualTo("UNCERTAIN");
            dispatcher(accepting(sent)).dispatchOne(); assertThat(sent).hasValue(1);
        } finally {
            jdbc.execute("drop trigger synthetic_ack on discord_request_alert_outbox");
            jdbc.execute("drop function reject_synthetic_ack()");
        }
    }

    @Test void arbitraryTransportExceptionsNeverPersistTheirTextOrReplay() {
        enqueue(UUID.randomUUID());
        dispatcher((expected, content, admission) -> { throw new IllegalStateException("fixture-secret-url"); }).dispatchOne();
        assertThat(state()).isEqualTo("UNCERTAIN");
        assertThat(jdbc.queryForObject("select outcome_code from discord_request_alert_outbox", String.class)).isEqualTo("UNCERTAIN");
        dispatcher((expected, content, admission) -> { throw new AssertionError("Unexpected replay"); }).dispatchOne();
    }

    @Test void dispatcherRefusesAnAmbientTransactionBeforeClaimOrIo() {
        enqueue(UUID.randomUUID());
        transactions.executeWithoutResult(status -> assertThatThrownBy(() -> dispatcher((a, b, c) -> {
            throw new AssertionError("Unexpected I/O");
        }).dispatchOne()).isInstanceOf(IllegalStateException.class));
        assertThat(state()).isEqualTo("PENDING");
    }

    @Test void precheckFailuresAndFractionalRateLimitsKeepPendingCompletionEmpty() {
        enqueue(UUID.randomUUID());
        var claim = store.claim(binding, now.get()).orElseThrow();
        store.finish(claim, RequestAlertTransport.Outcome.precheckRateLimited(Duration.ofMillis(1250)), now.get());
        assertThat(state()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select completed_at from discord_request_alert_outbox", java.sql.Timestamp.class)).isNull();
        assertThat(jdbc.queryForObject("select paused_until from discord_request_alert_destinations", java.sql.Timestamp.class).toInstant())
                .isEqualTo(now.get().plusMillis(1250));
        now.set(now.get().plusMillis(1250));
        claim = store.claim(binding, now.get()).orElseThrow();
        store.finish(claim, RequestAlertTransport.Outcome.of(RequestAlertTransport.Kind.PRECHECK_UNAVAILABLE), now.get());
        assertThat(state()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select completed_at from discord_request_alert_outbox", java.sql.Timestamp.class)).isNull();
        now.set(now.get().plusSeconds(60));
        claim = store.claim(binding, now.get()).orElseThrow();
        store.finish(claim, RequestAlertTransport.Outcome.of(RequestAlertTransport.Kind.PRECHECK_REJECTED), now.get());
        terminal("FAILED");
    }

    @Test void schemaRejectsNonterminalCompletionAndTerminalRowsWithClaims() {
        enqueue(UUID.randomUUID());
        assertThatThrownBy(() -> jdbc.update("update discord_request_alert_outbox set completed_at=now()"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        var claim = store.claim(binding, now.get()).orElseThrow();
        assertThatThrownBy(() -> jdbc.update("update discord_request_alert_outbox set state='UNCERTAIN', completed_at=now()"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        store.finish(claim, RequestAlertTransport.Outcome.of(RequestAlertTransport.Kind.UNCERTAIN), now.get());
        terminal("UNCERTAIN");
        assertThatThrownBy(() -> jdbc.update("update discord_request_alert_outbox set completed_at=null"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }
}
