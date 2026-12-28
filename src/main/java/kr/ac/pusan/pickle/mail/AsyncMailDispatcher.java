package kr.ac.pusan.pickle.mail;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Hands account mail to a background pool once the surrounding transaction has
 * committed.
 *
 * <p>Signup, verification resend and password reset answer uniformly whether or
 * not the address is on file, so the response <em>time</em> must not depend on
 * whether a mail went out either: a real SMTP send costs hundreds of
 * milliseconds, and a request that waits for one tells the caller that a mail
 * was sent, and therefore that the address exists. Dispatching here keeps every
 * such response equally fast, which also means the mail suppression windows
 * (e.g. one already-registered notice per hour) stay invisible from outside.</p>
 *
 * <p>Delivery metadata joins the caller's transaction, and SMTP leaves only after
 * that transaction commits. Delivery failures never change the caller's response
 * and only confirmed temporary SMTP rejections are retried. Bodies and tokens
 * stay in this process's bounded memory queue.</p>
 */
@Component
public class AsyncMailDispatcher {

    private static final Logger log = LoggerFactory.getLogger(AsyncMailDispatcher.class);

    private static final int THREADS = 2;
    /** Sends queued beyond this are dropped rather than allowed to grow unbounded. */
    private static final int QUEUE_CAPACITY = 1000;
    private static final List<Duration> RETRY_DELAYS = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5));
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(10);
    private static final long IDLE_POLL_MILLIS = 5;

    private final MailSender mailSender;
    private final MailDeliveryJournal journal;
    private final Supplier<Instant> now;
    private final ScheduledThreadPoolExecutor executor;
    private final List<Duration> retryDelays;
    private final int capacity;
    private final Semaphore admission;
    private final ConcurrentMap<UUID, AccountSend> owned = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    @Autowired
    public AsyncMailDispatcher(MailSender mailSender, MailDeliveryJournal journal) {
        this(mailSender, journal, THREADS, QUEUE_CAPACITY);
    }

    AsyncMailDispatcher(MailSender mailSender, MailDeliveryJournal journal, int threads, int queueCapacity) {
        this(mailSender, journal, threads, queueCapacity, Instant::now);
    }

    AsyncMailDispatcher(MailSender mailSender, MailDeliveryJournal journal, int threads, int queueCapacity,
            Supplier<Instant> now) {
        this(mailSender, journal, threads, queueCapacity, now, RETRY_DELAYS);
    }

    AsyncMailDispatcher(MailSender mailSender, MailDeliveryJournal journal, int threads, int queueCapacity,
            Supplier<Instant> now, List<Duration> retryDelays) {
        this.mailSender = mailSender;
        this.journal = journal;
        this.now = now;
        this.retryDelays = List.copyOf(retryDelays);
        this.capacity = threads + queueCapacity;
        // A mail owns one slot from admission through every delay and SMTP attempt.
        this.admission = new Semaphore(capacity);
        this.executor = new ScheduledThreadPoolExecutor(threads, runnable -> {
            Thread thread = new Thread(runnable, "account-mail");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Queues {@code message} for background delivery: after commit when a
     * transaction is running, immediately otherwise. Metadata registration uses
     * the caller's transaction; SMTP and subsequent evidence failures remain in
     * the background process.
     */
    @Transactional
    public void dispatch(MailMessage message) {
        dispatch(message, "account.mail", null, null);
    }

    /** Registers metadata in the caller's transaction; tokens and bodies are never journaled. */
    @Transactional
    public void dispatch(MailMessage message, String event, @Nullable UUID userPublicId,
            @Nullable Instant expiresAt) {
        dispatch(message, event, userPublicId, expiresAt, () -> true);
    }

    /** A delayed retry rechecks account-link validity without storing a token or body. */
    @Transactional
    public void dispatch(MailMessage message, String event, @Nullable UUID userPublicId,
            @Nullable Instant expiresAt, BooleanSupplier retryAllowed) {
        UUID deliveryId = journal.enqueueAccount(message.to(), event, userPublicId, expiresAt);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            submit(message, deliveryId, expiresAt, retryAllowed);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                submit(message, deliveryId, expiresAt, retryAllowed);
            }
        });
    }

    private void submit(MailMessage message, UUID deliveryId, @Nullable Instant expiresAt,
            BooleanSupplier retryAllowed) {
        if (!admission.tryAcquire()) {
            skip(deliveryId, executor.isShutdown() ? "QUEUE_STOPPED" : "QUEUE_FULL");
            return;
        }
        var send = new AccountSend(message, deliveryId, expiresAt, retryAllowed);
        owned.put(deliveryId, send);
        send.schedule(1, Duration.ZERO);
    }

    private void skip(UUID deliveryId, String code) {
        try {
            journal.skipAccount(deliveryId, code);
        } catch (RuntimeException evidenceFailure) {
            log.warn("account mail queue outcome unconfirmed for {} ({})", deliveryId, code);
        }
    }

    /** This process can account for these in-memory messages; another process cannot resume them. */
    public boolean ownsAccount(UUID deliveryId) {
        return owned.containsKey(deliveryId);
    }

    private final class AccountSend {
        private final MailMessage message;
        private final UUID deliveryId;
        private final @Nullable Instant expiresAt;
        private final BooleanSupplier retryAllowed;
        private final AtomicReference<@Nullable AccountAttempt> current = new AtomicReference<>();

        AccountSend(MailMessage message, UUID deliveryId, @Nullable Instant expiresAt,
                BooleanSupplier retryAllowed) {
            this.message = message;
            this.deliveryId = deliveryId;
            this.expiresAt = expiresAt;
            this.retryAllowed = retryAllowed;
        }

        void schedule(int number, Duration delay) {
            var attempt = new AccountAttempt(this, number);
            current.set(attempt);
            try {
                executor.schedule(attempt, delay.toNanos(), TimeUnit.NANOSECONDS);
            } catch (RejectedExecutionException shutdown) {
                attempt.cancelQueued();
            }
        }

        boolean isExpiredAt(Instant instant) {
            return expiresAt != null && !instant.isBefore(expiresAt);
        }

        void cancelQueued() {
            AccountAttempt attempt = current.get();
            if (attempt != null) attempt.cancelQueued();
        }

        void cancelDelayedRetry() {
            AccountAttempt attempt = current.get();
            if (attempt != null && attempt.number > 1) attempt.cancelQueued();
        }

        void interruptRunning() {
            AccountAttempt attempt = current.get();
            if (attempt != null) attempt.interruptRunning();
        }

        void complete(AccountAttempt attempt) {
            // A completed attempt must not release ownership of its scheduled successor.
            if (current.compareAndSet(attempt, null) && owned.remove(deliveryId, this)) admission.release();
        }
    }

    private final class AccountAttempt implements Runnable {
        private static final int QUEUED = 0;
        private static final int RUNNING = 1;
        private static final int FINISHED = 2;
        private final AccountSend send;
        private final int number;
        private final UUID owner = UUID.randomUUID();
        private final AtomicInteger phase = new AtomicInteger(QUEUED);
        private boolean attemptStarted;

        AccountAttempt(AccountSend send, int number) {
            this.send = send;
            this.number = number;
        }

        @Override
        public void run() {
            if (!phase.compareAndSet(QUEUED, RUNNING)) return;
            try {
                if (!eligible()) return;
                try {
                    if (!mailSender.sendIfPermitted(send.message, this::beginIfEligible)) return;
                } catch (RuntimeException failure) {
                    if (!attemptStarted) {
                        finishBeforeAttempt();
                        return;
                    }
                    var classified = MailDeliveryFailure.classify(failure);
                    if (!scheduleRetry(classified)) {
                        finish(classified.definiteFailure() ? "FAILED" : "UNKNOWN", classified.code());
                    }
                    return;
                }
                // A successful SMTP return and a failed DB write are separate outcomes.
                boolean interrupted = Thread.interrupted();
                try {
                    journal.finishAccountAttempt(send.deliveryId, owner, "SENT", null);
                } catch (RuntimeException persistenceFailure) {
                    finish("UNKNOWN", "RESULT_PERSISTENCE_FAILED");
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            } catch (RuntimeException evidenceFailure) {
                // Never send when its claim could not be recorded, and never log message material.
                log.warn("account mail evidence unavailable for {}", send.deliveryId);
            } finally {
                phase.set(FINISHED);
                send.complete(this);
            }
        }

        private boolean beginIfEligible() {
            if (!eligible()) return false;
            if (number > 1) {
                if (!send.retryAllowed.getAsBoolean()) {
                    journal.skipAccount(send.deliveryId, "ACCOUNT_LINK_INACTIVE");
                    return false;
                }
                if (!eligible()) return false;
            }
            attemptStarted = journal.beginAccountAttempt(send.deliveryId, owner);
            return attemptStarted;
        }

        private boolean scheduleRetry(MailDeliveryFailure failure) {
            if (!failure.temporaryRejection() || number > retryDelays.size() || executor.isShutdown()) return false;
            Duration delay = retryDelays.get(number - 1);
            Instant nextAttemptAt = now.get().plus(delay);
            if (send.isExpiredAt(nextAttemptAt)) return false;
            try {
                if (!journal.retryAccountAttempt(send.deliveryId, owner, nextAttemptAt)) return false;
            } catch (RuntimeException evidenceFailure) {
                log.warn("account mail retry was not recorded for {}", send.deliveryId);
                return false;
            }
            send.schedule(number + 1, delay);
            return true;
        }

        private boolean eligible() {
            if (stopping || (number > 1 && executor.isShutdown())) {
                journal.skipAccount(send.deliveryId, "QUEUE_STOPPED");
                return false;
            }
            if (send.isExpiredAt(now.get())) {
                journal.skipAccount(send.deliveryId, "EXPIRED_MESSAGE");
                return false;
            }
            return true;
        }

        private void finishBeforeAttempt() {
            if (!stopping) {
                log.warn("account mail did not enter SMTP for {}", send.deliveryId);
                return;
            }
            boolean interrupted = Thread.interrupted();
            try {
                journal.skipAccount(send.deliveryId, "QUEUE_STOPPED");
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }

        private void finish(String state, @Nullable String code) {
            boolean interrupted = Thread.interrupted();
            try {
                journal.finishAccountAttempt(send.deliveryId, owner, state, code);
            } catch (RuntimeException persistenceFailure) {
                log.warn("account mail outcome unconfirmed for {} ({})", send.deliveryId, code);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }

        void cancelQueued() {
            if (!phase.compareAndSet(QUEUED, FINISHED)) return;
            try {
                skip(send.deliveryId, "QUEUE_STOPPED");
            } finally {
                send.complete(this);
            }
        }

        void interruptRunning() {
            if (phase.get() == RUNNING) finish("UNKNOWN", "PROCESS_STOPPED");
        }
    }

    /**
     * Blocks until every dispatched send has finished, at most {@code timeout};
     * returns false if sends were still pending when it gave up. Used on shutdown
     * so a graceful stop does not silently drop queued mail, and by tests as a
     * barrier before asserting on what was sent.
     */
    public boolean awaitIdle(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (admission.availablePermits() < capacity) {
            if (System.nanoTime() - deadline >= 0) {
                return false;
            }
            try {
                Thread.sleep(IDLE_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    @PreDestroy
    void shutdown() {
        shutdown(SHUTDOWN_GRACE);
    }

    void shutdown(Duration grace) {
        executor.shutdown();
        // The grace period drains first attempts while delayed retries give up their slots.
        owned.values().forEach(AccountSend::cancelDelayedRetry);
        if (!awaitIdle(grace)) {
            log.warn("shutting down with {} account mail(s) still pending", capacity - admission.availablePermits());
        }
        stopping = true;
        // Stop queued messages before interruption; original running owners may report a late result.
        owned.values().forEach(AccountSend::cancelQueued);
        owned.values().forEach(AccountSend::interruptRunning);
        executor.shutdownNow();
    }
}
