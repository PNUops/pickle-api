package kr.ac.pusan.pickle.llm.alert;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import kr.ac.pusan.pickle.admin.InstitutionAccountAccess;
import kr.ac.pusan.pickle.llm.openrouter.OpenRouterAllocationQuery;
import kr.ac.pusan.pickle.notification.NotificationService;
import kr.ac.pusan.pickle.orgs.OrgAdministrationLock;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.security.institution.InstitutionActorProvider;
import kr.ac.pusan.pickle.security.institution.InstitutionWork;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Evaluates committed allocation against the last complete, current vendor observation. */
@Service
public class LlmAccountShortageService {
    private static final Duration STALE_AFTER = Duration.ofMinutes(30);

    private final JdbcTemplate jdbc;
    private final OpenRouterAllocationQuery allocations;
    private final InstitutionActorProvider actors;
    private final InstitutionAccountAccess financeAccess;
    private final OrgAdministrationLock administrationLock;
    private final NotificationService notifications;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public LlmAccountShortageService(JdbcTemplate jdbc, OpenRouterAllocationQuery allocations,
            InstitutionActorProvider actors, InstitutionAccountAccess financeAccess,
            OrgAdministrationLock administrationLock, NotificationService notifications,
            PlatformTransactionManager manager, Clock clock) {
        this.jdbc = jdbc;
        this.allocations = allocations;
        this.actors = actors;
        this.financeAccess = financeAccess;
        this.administrationLock = administrationLock;
        this.notifications = notifications;
        this.transactions = new TransactionTemplate(manager);
        this.clock = clock;
    }

    public void evaluate() {
        List<Long> accounts = jdbc.queryForList("""
                select id from openrouter_accounts
                 where status='ACTIVE' and paired_window_id is not null
                 order by id
                """, Long.class);
        accounts.forEach(this::evaluateAccount);
    }

    public int evaluateAccount(long accountId) {
        return Objects.requireNonNull(transactions.execute(status -> evaluateInTransaction(accountId)));
    }

    private int evaluateInTransaction(long accountId) {
        administrationLock.acquire();
        Instant now = clock.instant();
        List<Observation> observations = jdbc.query("""
                select a.public_id, a.org_id, o.public_id as org_public_id,
                       a.credits_total - a.credits_usage as balance, a.paired_keys_observed_at
                  from openrouter_accounts a join orgs o on o.id = a.org_id
                 where a.id=? and a.status='ACTIVE' and a.paired_window_id is not null
                   and a.poll_claim_token is null
                   and a.credits_total is not null and a.credits_usage is not null
                   and a.credits_error is null and a.keys_error is null
                   and a.credits_observed_at = a.paired_credits_observed_at
                   and a.credits_last_success_at = a.paired_credits_observed_at
                   and a.keys_last_success_at = a.paired_keys_observed_at
                   and a.paired_keys_observed_at <= a.paired_credits_observed_at
                   and a.paired_keys_observed_at > ? and a.paired_credits_observed_at <= ?
                 for update of a
                """, (rs, i) -> new Observation(rs.getObject("public_id", UUID.class), rs.getLong("org_id"),
                rs.getObject("org_public_id", UUID.class), rs.getBigDecimal("balance"),
                rs.getTimestamp("paired_keys_observed_at").toInstant()),
                accountId, Timestamp.from(now.minus(STALE_AFTER)), Timestamp.from(now));
        if (observations.isEmpty()) { return 0; }
        Observation observation = observations.getFirst();
        OpenRouterAllocationQuery.Allocation allocation = allocations.forAccount(accountId);
        if (allocation.usageUnreportedKeyCount() != 0 || crossesResetWindow(observation, allocation, now)) {
            return 0;
        }

        boolean shortage = allocation.remainingCommitment().compareTo(observation.balance().max(BigDecimal.ZERO)) > 0;
        List<Boolean> previous = jdbc.queryForList("""
                select shortage from llm_account_allocation_shortage_state where account_id=?
                """, Boolean.class, accountId);
        // The account row serializes state changes and publication in this transaction.
        if (previous.isEmpty()) {
            jdbc.update("""
                    insert into llm_account_allocation_shortage_state (account_id, shortage, episode)
                    values (?, ?, 0)
                    """, accountId, shortage);
            return 0;
        }
        if (previous.getFirst() == shortage) { return 0; }
        if (!shortage) {
            jdbc.update("update llm_account_allocation_shortage_state set shortage=false where account_id=?", accountId);
            return 0;
        }
        Long episode = jdbc.queryForObject("""
                update llm_account_allocation_shortage_state set shortage=true, episode=episode+1
                 where account_id=? returning episode
                """, Long.class, accountId);
        return notifications.publishAccountShortage(financeReaders(observation.orgId()), observation.accountPublicId(),
                observation.orgPublicId(), Objects.requireNonNull(episode));
    }

    private static boolean crossesResetWindow(Observation observation,
            OpenRouterAllocationQuery.Allocation allocation, Instant now) {
        LocalDate currentDay = now.atOffset(ZoneOffset.UTC).toLocalDate();
        if (currentDay.equals(observation.keysObservedAt().atOffset(ZoneOffset.UTC).toLocalDate())) {
            return false;
        }
        return allocation.committedDaily().signum() > 0
                || (currentDay.getDayOfWeek() == DayOfWeek.MONDAY && allocation.committedWeekly().signum() > 0)
                || (currentDay.getDayOfMonth() == 1 && allocation.committedMonthly().signum() > 0);
    }

    private List<Long> financeReaders(long orgId) {
        List<ReaderCandidate> candidates = jdbc.query("""
                select u.public_id, u.token_version from user_org_roles r join users u on u.id=r.user_id
                 where r.org_id=? and u.status='ACTIVE' and u.role in ('ORG_ADMIN','ORG_MANAGER','ORG_VIEWER')
                 order by u.id
                """, (rs, i) -> new ReaderCandidate(rs.getObject("public_id", UUID.class), rs.getInt("token_version")),
                orgId);
        return candidates.stream().map(candidate -> actors.loadAfterAdministrationLock(candidate.publicId(), candidate.tokenVersion()))
                .flatMap(Optional::stream).filter(actor -> actor.role().isOrgTier())
                .filter(actor -> financeAccess.work(actor, InstitutionWork.INSTITUTION_ACCOUNT_FINANCE_READ, orgId))
                .map(AuthenticatedUser::id).toList();
    }

    private record Observation(UUID accountPublicId, long orgId, UUID orgPublicId, BigDecimal balance,
            Instant keysObservedAt) { }

    private record ReaderCandidate(UUID publicId, int tokenVersion) { }
}
