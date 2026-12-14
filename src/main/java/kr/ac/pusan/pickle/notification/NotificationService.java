package kr.ac.pusan.pickle.notification;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import kr.ac.pusan.pickle.access.AccessGranteeType;
import kr.ac.pusan.pickle.access.ResourceAccessGrant;
import kr.ac.pusan.pickle.access.ResourceAccessGrantRepository;
import kr.ac.pusan.pickle.access.ResourceRole;
import kr.ac.pusan.pickle.access.ResourceType;
import kr.ac.pusan.pickle.common.error.ApiException;
import kr.ac.pusan.pickle.common.error.ErrorCodes;
import kr.ac.pusan.pickle.workspace.WorkspaceMember;
import kr.ac.pusan.pickle.workspace.WorkspaceMemberRepository;
import kr.ac.pusan.pickle.workspace.WorkspaceMemberRole;
import kr.ac.pusan.pickle.notification.dto.NotificationView;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.user.User;
import kr.ac.pusan.pickle.user.UserRepository;
import kr.ac.pusan.pickle.user.UserRole;
import kr.ac.pusan.pickle.user.UserStatus;
import kr.ac.pusan.pickle.vm.Vm;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Publishes in-app notifications and handles read receipts (contract tag
 * {@code notifications}).
 *
 * <p>{@link #publish} INSERTs rows <b>inside the caller's transaction</b> so a
 * rolled-back business tx leaves no orphan notification; callers without an
 * active tx (pipeline jobs commit step-by-step) write immediately. Per-user
 * dedup collisions ({@code dedup_key}) are absorbed by
 * {@code ON CONFLICT DO NOTHING} — a duplicate publish is a per-recipient
 * no-op. Email delivery is asynchronous: rows start {@code PENDING} and
 * {@link NotificationDispatchJob} drains them ({@code SKIPPED} is written by
 * the dispatcher only for legacy recipients without an address snapshot).</p>
 */
@Service
public class NotificationService {

    @org.springframework.beans.factory.annotation.Autowired
    private kr.ac.pusan.pickle.orgs.OrgAdministrationLock orgAdministrationLock;
    @org.springframework.beans.factory.annotation.Autowired
    private kr.ac.pusan.pickle.admin.AdminOrgOperationsQueryService orgOperationsQuery;
    @org.springframework.beans.factory.annotation.Autowired
    private kr.ac.pusan.pickle.mail.MailDeliveryJournal deliveryJournal;

    private static final String INSERT_SQL = """
            insert into notifications
                (user_id, event, title, body, link_path, importance, payload, dedup_key, status,
                 bundle, recipient_email)
            values (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?::notification_status, ?, (select email from users where id = ?))
            on conflict (user_id, dedup_key) where dedup_key is not null do nothing returning id
            """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final NotificationComposer composer;
    private final NotificationRepository notificationRepository;
    private final WorkspaceMemberRepository workspaceMemberRepository;
    private final ResourceAccessGrantRepository grantRepository;
    private final UserRepository userRepository;
    private final NotificationAudience audience;

    public NotificationService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper,
            NotificationComposer composer, NotificationRepository notificationRepository,
            WorkspaceMemberRepository workspaceMemberRepository,
            ResourceAccessGrantRepository grantRepository, UserRepository userRepository, NotificationAudience audience) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.composer = composer;
        this.notificationRepository = notificationRepository;
        this.workspaceMemberRepository = workspaceMemberRepository;
        this.grantRepository = grantRepository;
        this.userRepository = userRepository;
        this.audience = audience;
    }

    // ── publishing ─────────────────────────────────────────────────────────

    /** Single-recipient convenience for {@link #publish(Collection, NotificationEvent, Map, String)}. */
    @Transactional
    public void publish(long recipientUserId, NotificationEvent event, Map<String, Object> args,
            String dedupKey) {
        publish(List.of(recipientUserId), event, args, dedupKey);
    }

    /**
     * Renders the event once and inserts one row per recipient in the caller's
     * transaction. {@code dedupKey} (nullable) makes the publish idempotent
     * per recipient.
     */
    @Transactional
    public void publish(Collection<Long> recipientUserIds, NotificationEvent event,
            Map<String, Object> args, String dedupKey) {
        insert(recipientUserIds, event, args, dedupKey, false);
    }

    /**
     * {@link #publish(Collection, NotificationEvent, Map, String)} for
     * recipients who are told because they administer something. Their mail
     * may wait and go out together with others ({@link NotificationDispatchJob});
     * the inbox row is there at once all the same.
     *
     * <p>Decided per row, not per event: {@code request.submitted} reaches the
     * requester too, and the requester's mail must not wait. A HIGH notice is
     * never held — what it reports is something to act on now.</p>
     */
    @Transactional
    public void publishToAdmins(Collection<Long> recipientUserIds, NotificationEvent event,
            Map<String, Object> args, String dedupKey) {
        insert(recipientUserIds, event, args, dedupKey, true);
    }

    /** Freezes request recipients in the request transaction; delivery does not reselect them. */
    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void publishRequestSubmitted(long requestId, java.util.UUID requestPublicId,
            java.util.UUID orgPublicId, long requesterId, Map<String, Object> args) {
        orgAdministrationLock.acquire();
        Map<String, Object> requester = jdbcTemplate.queryForMap(
                "select public_id, email, name, status::text from users where id = ?", requesterId);
        java.util.UUID requesterPublicId = (java.util.UUID) requester.get("public_id");
        var requestTarget = jdbcTemplate.queryForMap("select resource_type::text,workspace_id,org_id from requests where id=?", requestId);
        java.util.UUID actualOrg = jdbcTemplate.queryForObject("select public_id from orgs where id=?",
                java.util.UUID.class, requestTarget.get("org_id"));
        if (!orgPublicId.equals(actualOrg)) { throw new IllegalStateException("Request notification institution must match the stored request"); }
        var snapshot = orgOperationsQuery.forSelection(actualOrg, requesterPublicId,
                kr.ac.pusan.pickle.access.ResourceType.valueOf(requestTarget.get("resource_type").toString()),
                ((Number) requestTarget.get("workspace_id")).longValue());
        List<Long> inserted = jdbcTemplate.query("""
                insert into request_notification_selections (request_id, org_id, policy_revision, mail_mode, recipients)
                values (?, (select id from orgs where public_id = ?), ?, ?, ?::jsonb)
                on conflict (request_id) do nothing returning id
                """, (rs, index) -> rs.getLong("id"), requestId, orgPublicId, snapshot.revision(),
                snapshot.mailMode() == null ? "LEGACY" : snapshot.mailMode().name(),
                objectMapper.writeValueAsString(Map.of("staff", snapshot.members(), "requester",
                        Map.of("userId", requesterPublicId, "email", requester.get("email").toString(),
                                "name", requester.get("name").toString(), "status", requester.get("status").toString()))));
        if (inserted.isEmpty()) return;
        long selectionId = inserted.getFirst();
        insertFrozen(requesterId, NotificationEvent.REQUEST_SUBMITTED, args,
                "request_submitted:" + requestPublicId + ":requester", false, selectionId,
                requester.get("email").toString(), "ACTIVE".equals(requester.get("status")), "ACCOUNT_INACTIVE");
        Map<String, Object> adminArgs = new java.util.LinkedHashMap<>(args);
        adminArgs.put("admin", true);
        for (var member : snapshot.members()) {
            if (!Boolean.TRUE.equals(member.inAppRecipient())) continue;
            long userId = jdbcTemplate.queryForObject("select id from users where public_id = ?",
                    Long.class, member.userId());
            insertFrozen(userId, NotificationEvent.REQUEST_SUBMITTED, adminArgs,
                    "request_submitted:" + requestPublicId + ":admin", true, selectionId,
                    member.email(), Boolean.TRUE.equals(member.currentMailRecipient()), "NOT_SELECTED");
        }
    }

    private void insertFrozen(long userId, NotificationEvent event, Map<String, Object> args,
            String dedupKey, boolean admin, long selectionId, String address, boolean mailSelected,
            String skipReason) {
        var composed = composer.compose(event, args);
        List<Long> inserted = jdbcTemplate.queryForList("""
                insert into notifications (user_id, event, title, body, link_path, importance, payload,
                    dedup_key, status, bundle, request_selection_id, recipient_email, skip_reason)
                values (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?::notification_status, ?, ?, ?, ?)
                on conflict (user_id, dedup_key) where dedup_key is not null do nothing returning id
                """, Long.class, userId, composed.eventId(), composed.title(), composed.body(), composed.linkPath(),
                composed.importance().name(), composed.payload() == null ? null
                        : objectMapper.writeValueAsString(composed.payload()), dedupKey,
                mailSelected ? "PENDING" : "SKIPPED", admin && mailSelected, selectionId, address,
                mailSelected ? null : skipReason);
        deliveryJournal.importNotifications(inserted);
    }

    private void insert(Collection<Long> recipientUserIds, NotificationEvent event,
            Map<String, Object> args, String dedupKey, boolean toAdmins) {
        if (event == NotificationEvent.LLM_USAGE_THRESHOLD || event == NotificationEvent.LLM_ACCOUNT_ALLOCATION_SHORTAGE) {
            throw new IllegalArgumentException("Financial notifications require their explicit delivery policy");
        }
        if (recipientUserIds.isEmpty()) {
            return;
        }
        NotificationComposer.Composed composed = composer.compose(event, args);
        String payloadJson = composed.payload() == null ? null
                : objectMapper.writeValueAsString(composed.payload());
        String status = NotificationStatus.PENDING.name();
        boolean bundle = toAdmins && composed.importance() == NotificationImportance.NORMAL;
        for (Long userId : recipientUserIds) {
            List<Long> inserted = jdbcTemplate.queryForList(INSERT_SQL, Long.class, userId, composed.eventId(), composed.title(),
                    composed.body(), composed.linkPath(), composed.importance().name(),
                    payloadJson, dedupKey, status, bundle, userId);
            deliveryJournal.importNotifications(inserted);
        }
    }

    /** Small usage-only selection: console always, mail only for a selected 100% row. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public int publishUsage(long userId, kr.ac.pusan.pickle.llm.LlmApiKey key,
            kr.ac.pusan.pickle.llm.alert.UsageAlertFacts facts, java.time.Instant evaluatedAt, String dedupKey,
            boolean mailSelected) {
        if (facts.stage() != 80 && facts.stage() != 100) {
            throw new IllegalArgumentException("A usage notification needs a supported threshold stage");
        }
        boolean selected = mailSelected && facts.stage() == 100;
        var composed = composer.usageThreshold(key.getPublicId(), key.getName(), facts, evaluatedAt);
        List<Long> inserted = jdbcTemplate.queryForList("""
                insert into notifications(user_id,event,title,body,link_path,importance,payload,
                    dedup_key,status,bundle,recipient_email,skip_reason)
                select u.id,?,?,?,?, 'NORMAL',?::jsonb,?,?::notification_status,false,u.email,?
                  from users u join llm_api_keys k on k.id=?
                 where u.id=? and k.status='ACTIVE' and (k.expires_at is null or k.expires_at>now())
                   and (case when ?='TOKEN' then k.daily_tokens::numeric=?::numeric
                        else k.credit_limit=?::numeric and k.openrouter_key_hash is not null
                         and k.credit_limit_reset::text is not distinct from ? end)
                   and %s
                on conflict(user_id,dedup_key) where dedup_key is not null do nothing returning id
                """.formatted(kr.ac.pusan.pickle.llm.alert.LlmUsageAlertAccess.keyRead("k", "u.id")),
                Long.class, composed.eventId(), composed.title(), composed.body(), composed.linkPath(),
                objectMapper.writeValueAsString(composed.payload()), dedupKey,
                selected ? "PENDING" : "SKIPPED", selected ? null
                        : facts.stage() == 80 ? "USAGE_CONSOLE_ONLY" : "USAGE_MAIL_DISABLED",
                key.getId(), userId, facts.axis().name(), facts.limit(), facts.limit(),
                facts.period() == kr.ac.pusan.pickle.llm.alert.UsageAlertPeriod.TOTAL ? null : facts.period().name());
        deliveryJournal.importNotifications(inserted);
        return inserted.size();
    }

    /** Records one in-app notice per selected reader and episode, with no SMTP recipient. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public int publishAccountShortage(Collection<Long> financeReaders, UUID accountId, UUID orgId, long episode) {
        var composed = composer.compose(NotificationEvent.LLM_ACCOUNT_ALLOCATION_SHORTAGE,
                Map.of("accountId", accountId, "orgId", orgId));
        String payload = objectMapper.writeValueAsString(composed.payload());
        String dedup = "llm_account_shortage:" + accountId + ":" + episode;
        int inserted = 0;
        for (long userId : financeReaders) {
            List<Long> ids = jdbcTemplate.queryForList("""
                    insert into notifications (user_id,event,title,body,link_path,importance,payload,dedup_key,status,skip_reason)
                    values (?,?,?,?,?,?,?::jsonb,?,'SKIPPED','ACCOUNT_SHORTAGE_CONSOLE_ONLY')
                    on conflict (user_id, dedup_key) where dedup_key is not null do nothing returning id
                    """, Long.class, userId, composed.eventId(), composed.title(), composed.body(), composed.linkPath(),
                    composed.importance().name(), payload, dedup);
            deliveryJournal.importNotifications(ids);
            inserted += ids.size();
        }
        return inserted;
    }

    // ── recipient resolution helpers (ACTIVE users only) ───────────────────

    /** ACTIVE owners of the workspace. */
    public List<Long> workspaceOwnerIds(long workspaceId) {
        List<Long> memberIds = workspaceMemberRepository.findByWorkspaceIdOrderByIdAsc(workspaceId).stream()
                .filter(m -> m.getRole() == WorkspaceMemberRole.OWNER)
                .map(WorkspaceMember::getUserId)
                .toList();
        return activeAmong(memberIds);
    }

    /**
     * Who hears about one VM's operational life — expiry, provisioning
     * outcomes, a domain or route that failed: the people its access list makes
     * responsible for it, plus the owners of the workspace that owns it.
     *
     * <p>This used to be the workspace's owners and editors. That rung no longer
     * says anything about a particular VM, so the question moved to the VM's
     * own list; right after the changeover both answers name the same people.
     */
    public List<Long> vmResponsibleIds(Vm vm) {
        return resourceRecipients(ResourceType.VM, vm.getId(), vm.getWorkspaceId(),
                List.of(ResourceRole.OWNER, ResourceRole.EDITOR));
    }

    /** Narrower audience: only those the list makes an owner of the VM. */
    public List<Long> vmOwnerIds(Vm vm) {
        return resourceRecipients(ResourceType.VM, vm.getId(), vm.getWorkspaceId(),
                List.of(ResourceRole.OWNER));
    }

    /**
     * Everyone the VM concerns — every grantee at any rung plus the workspace's
     * owners. For news that matters to whoever was using it, above all its
     * deletion.
     */
    public List<Long> vmAudienceIds(Vm vm) {
        return resourceRecipients(ResourceType.VM, vm.getId(), vm.getWorkspaceId(),
                List.of(ResourceRole.values()));
    }

    /**
     * Who hears about one resource, whatever kind it is: the people its access
     * list names at the given rungs, plus the owners of the workspace that owns
     * it. The rule is the same for every type — a grant is a grant — so a second
     * kind of resource answers this question by calling here with its own type
     * rather than by growing a parallel audience rule beside this one.
     */
    public List<Long> resourceRecipients(ResourceType type, long resourceId, long workspaceId,
            Collection<ResourceRole> roles) {
        Set<Long> ids = grantRepository
                .findByResourceTypeAndResourceIdAndGranteeTypeAndRoleIn(type,
                        resourceId, AccessGranteeType.USER, roles)
                .stream()
                .map(ResourceAccessGrant::getUserId)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        ids.addAll(workspaceMemberRepository.findByWorkspaceIdOrderByIdAsc(workspaceId).stream()
                .filter(m -> m.getRole() == WorkspaceMemberRole.OWNER)
                .map(WorkspaceMember::getUserId)
                .toList());
        return activeAmong(List.copyOf(ids));
    }

    private List<Long> activeAmong(List<Long> userIds) {
        return userRepository.findAllById(userIds).stream()
                .filter(user -> user.getStatus() == UserStatus.ACTIVE)
                .map(User::getId)
                .toList();
    }

    /** Every ACTIVE member of the workspace. */
    public List<Long> workspaceMemberIds(long workspaceId) {
        List<Long> memberIds = workspaceMemberRepository.findByWorkspaceIdOrderByIdAsc(workspaceId).stream()
                .map(WorkspaceMember::getUserId)
                .toList();
        return userRepository.findAllById(memberIds).stream()
                .filter(user -> user.getStatus() == UserStatus.ACTIVE)
                .map(User::getId)
                .toList();
    }

    /** Active holders of an actual complete FULL assignment in this institution. */
    public List<Long> orgAdminIds(long orgId) {
        return orgOperationsQuery.activeFullAccounts(orgId).stream().map(publicId -> jdbcTemplate.queryForObject(
                "select id from users where public_id=?", Long.class, publicId)).toList();
    }

    /** All ACTIVE SYS_ADMINs. */
    public List<Long> sysAdminIds() {
        return userRepository.findByRole(UserRole.SYS_ADMIN).stream()
                .filter(user -> user.getStatus() == UserStatus.ACTIVE)
                .map(User::getId)
                .toList();
    }

    // ── read receipts ──────────────────────────────────────────────────────

    /**
     * Marks one own notification read. Idempotent: {@code readAt} is
     * first-write-wins and a re-read answers 200 with the original timestamp.
     * Other users' rows answer 404 (existence masked).
     */
    @Transactional
    public NotificationView markRead(AuthenticatedUser actor, UUID notificationId) {
        Notification notification = notificationRepository
                .findByPublicId(notificationId)
                .filter(row -> row.getUserId() == actor.id().longValue())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                        ErrorCodes.RESOURCE_NOT_FOUND,
                        "리소스를 찾을 수 없어요", "해당 알림을 찾을 수 없어요."));
        boolean visible = Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                select exists(select 1 from notifications n where n.id=? and n.user_id=? and %s)
                """.formatted(NotificationAudience.INBOX_ROW), Boolean.class,
                notification.getId(), actor.id(), audience.financeInstitutions(actor)));
        if (!visible) {
            throw new ApiException(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND,
                    "리소스를 찾을 수 없어요", "해당 알림을 찾을 수 없어요.");
        }
        // microsecond precision: what PostgreSQL stores — the immediate
        // response and every later read then render the identical timestamp
        notification.markRead(java.time.Instant.now()
                .truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        return NotificationView.from(notification);
    }

    /** Marks every unread own notification read; returns the update count. */
    @Transactional
    public int markAllRead(AuthenticatedUser actor) {
        return jdbcTemplate.update("""
                update notifications n set read_at = now()
                 where n.user_id = ? and n.read_at is null and %s
                """.formatted(NotificationAudience.INBOX_ROW), actor.id(), audience.financeInstitutions(actor));
    }
}
