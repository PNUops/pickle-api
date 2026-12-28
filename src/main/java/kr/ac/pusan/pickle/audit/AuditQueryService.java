package kr.ac.pusan.pickle.audit;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import kr.ac.pusan.pickle.audit.dto.ActivityEntryResponse;
import kr.ac.pusan.pickle.audit.dto.AuditLogViewResponse;
import kr.ac.pusan.pickle.common.web.CursorPageResponse;
import kr.ac.pusan.pickle.common.web.PageResponse;
import kr.ac.pusan.pickle.orgs.OrgScope;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.security.institution.InstitutionAuthorization;
import kr.ac.pusan.pickle.security.institution.InstitutionWork;
import kr.ac.pusan.pickle.common.error.ApiException;
import kr.ac.pusan.pickle.common.error.ErrorCodes;
import kr.ac.pusan.pickle.common.error.FieldValidationError;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Read side of {@code audit_logs} (contract {@code listMyActivity} /
 * {@code listAuditLogs}). JdbcTemplate-only by design — the table is
 * append-only with no JPA entity, so no accidental mutation path exists.
 *
 * <p>Scoping is enforced <b>in SQL</b>: {@code /me/activity} is hard-bound to
 * {@code actor_id = principal}. Institution audit work requires a verified,
 * immutable target institution before count and page, independently of the
 * actor's current memberships. Genuinely unclassified history is SYS-only.
 * Date bounds are KST calendar days.</p>
 */
@Service
public class AuditQueryService {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /**
     * Representative organisation name for the audit row's actor (v0.9.0 display
     * field): the smallest id among the organisations the actor holds a role in,
     * whatever that role is, else the smallest derived from the actor's
     * workspace resources (requests / non-DELETED VMs — the canonical rule,
     * {@code OrgMembershipSql}). "Smallest" is arbitrary and deliberately so:
     * the column names one organisation for display and an account may belong
     * to several. Null for system rows and actors with no organisation at all.
     * Correlated on
     * {@code u}/{@code a} from the outer query; binds no positional parameters.
     */
    private static final String ACTOR_ORG_NAME = """
            (select o.name from orgs o where o.id = coalesce(
                 (select min(uor.org_id) from user_org_roles uor where uor.user_id = a.actor_id), (
                 select min(dro.org_id) from (
                     select lr.org_id from requests lr
                       join workspace_members gm on gm.workspace_id = lr.workspace_id
                      where gm.user_id = a.actor_id
                     union
                     select lv.org_id from vms lv
                       join workspace_members gm2 on gm2.workspace_id = lv.workspace_id
                      where gm2.user_id = a.actor_id and lv.status <> 'DELETED'
                 ) dro)))""";

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final InstitutionAuthorization authorization;

    public AuditQueryService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper, InstitutionAuthorization authorization) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public PageResponse<ActivityEntryResponse> myActivity(long actorId, String action,
            LocalDate from, LocalDate to, int page, int size) {
        StringBuilder where = new StringBuilder(" where a.actor_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(actorId);
        appendFilters(where, params, "a", action, from, to);

        long total = queryCount("select count(*) from audit_logs a" + where, params);
        params.add(size);
        params.add((long) page * size);
        List<ActivityEntryResponse> content = jdbcTemplate.query("""
                select a.public_id, a.action, a.target_type, a.target_id, a.detail, a.ip,
                       a.created_at
                  from audit_logs a"""
                + where + " order by a.created_at desc, a.id desc limit ? offset ?",
                (rs, rowNum) -> new ActivityEntryResponse(rs.getObject("public_id", UUID.class),
                        rs.getString("action"), rs.getString("target_type"),
                        rs.getString("target_id"),
                        detailOf(rs.getString("detail")), rs.getString("ip"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()),
                params.toArray());
        return pageOf(content, page, size, total);
    }

    @Transactional(readOnly = true)
    public PageResponse<AuditLogViewResponse> adminAudit(AuthenticatedUser actor,
            UUID actorId, String actorEmail, String action, String targetType, String targetId,
            LocalDate from, LocalDate to, UUID orgId, UUID targetOrgId, int page, int size) {
        AdminFilter filter = adminFilter(actor, actorEmail, actorId, action, targetType, targetId,
                from, to, orgId, targetOrgId);
        long total = queryCount("select count(*)" + ADMIN_BASE + filter.where(), filter.params());
        List<Object> params = new ArrayList<>(filter.params());
        params.add(size);
        params.add((long) page * size);
        List<AuditLogViewResponse> content = jdbcTemplate.query(ADMIN_SELECT + ADMIN_BASE
                + filter.where() + " order by a.created_at desc, a.id desc limit ? offset ?",
                (rs, rowNum) -> adminRow(rs), params.toArray());
        return pageOf(content, page, size, total);
    }

    /**
     * Keyset variant of {@link #adminAudit}: rows are ordered by the total order
     * {@code (created_at desc, id desc)} and each page resumes strictly after the
     * cursor's tuple, so rows appended while paging never shift or duplicate a page.
     * created_at is the transaction start, so a row whose created_at sorts ahead of
     * the cursor (on a page already read) but which committed after that page was
     * read is not returned by this walk; reading again from the newest row shows it.
     * Rows that sort behind the cursor are returned on a later page. The scope
     * predicate is part of the same WHERE clause as the cursor, so a forged cursor can
     * only change the position, never the visible set. An omitted, empty or
     * whitespace-only cursor reads from the newest row; any other value that does not
     * decode, or decodes to a time, nanosecond or id outside the accepted range, is a 422.
     * An in-range position need not name an existing row.
     */
    @Transactional(readOnly = true)
    public CursorPageResponse<AuditLogViewResponse> adminAuditByCursor(AuthenticatedUser actor,
            UUID actorId, String actorEmail, String action, String targetType, String targetId,
            LocalDate from, LocalDate to, UUID orgId, UUID targetOrgId, String cursor, int size) {
        AdminFilter filter = adminFilter(actor, actorEmail, actorId, action, targetType, targetId,
                from, to, orgId, targetOrgId);
        StringBuilder where = new StringBuilder(filter.where());
        List<Object> params = new ArrayList<>(filter.params());
        if (cursor != null && !cursor.isBlank()) {
            Cursor position = Cursor.decode(cursor);
            where.append(" and (a.created_at, a.id) < (?, ?)");
            params.add(Timestamp.from(position.createdAt()));
            params.add(position.id());
        }
        params.add(size + 1);
        List<CursorRow> rows = jdbcTemplate.query(ADMIN_SELECT + ", a.id as row_id" + ADMIN_BASE
                + where + " order by a.created_at desc, a.id desc limit ?",
                (rs, rowNum) -> new CursorRow(adminRow(rs), rs.getLong("row_id")),
                params.toArray());
        boolean hasNext = rows.size() > size;
        List<CursorRow> pageRows = hasNext ? rows.subList(0, size) : rows;
        String nextCursor = null;
        if (hasNext) {
            CursorRow last = pageRows.get(pageRows.size() - 1);
            nextCursor = new Cursor(last.view().createdAt(), last.id()).encode();
        }
        return new CursorPageResponse<>(pageRows.stream().map(CursorRow::view).toList(), size,
                hasNext, nextCursor);
    }

    private record CursorRow(AuditLogViewResponse view, long id) {
    }

    private record AdminFilter(String where, List<Object> params) {
    }

    private static final Instant EARLIEST_POSITION = Instant.parse("1970-01-01T00:00:00Z");
    private static final Instant LATEST_POSITION = Instant.parse("9999-12-31T23:59:59Z");

    /** Opaque resume position: the last row's timestamp (microsecond precision) and row id. */
    private record Cursor(Instant createdAt, long id) {
        String encode() {
            String raw = createdAt.getEpochSecond() + "." + createdAt.getNano() + ":" + id;
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String cursor) {
            try {
                String raw = new String(Base64.getUrlDecoder().decode(cursor.strip()),
                        StandardCharsets.UTF_8);
                String[] parts = raw.split("[.:]");
                if (parts.length != 3) {
                    throw new IllegalArgumentException("shape");
                }
                long nanos = Long.parseLong(parts[1]);
                if (nanos < 0 || nanos >= 1_000_000_000L) {
                    throw new IllegalArgumentException("nanos");
                }
                Instant createdAt = Instant.ofEpochSecond(Long.parseLong(parts[0]), nanos);
                long id = Long.parseLong(parts[2]);
                // Only a position a real row could hold: inside the years PostgreSQL
                // and java.sql.Timestamp both accept, and a positive row id. Anything
                // else would otherwise fail later as a 500 instead of a 422.
                if (createdAt.isBefore(EARLIEST_POSITION) || createdAt.isAfter(LATEST_POSITION)
                        || id <= 0) {
                    throw new IllegalArgumentException("range");
                }
                return new Cursor(createdAt, id);
            } catch (RuntimeException e) {
                throw ApiException.validationFailed(List.of(new FieldValidationError("cursor",
                        "이전 응답의 nextCursor 값을 그대로 넘겨 주세요.")));
            }
        }
    }

    private static final String ADMIN_BASE =
            " from audit_logs a left join users u on u.id = a.actor_id";

    // u.public_id, not a.actor_id: the actor is reported by the identifier the API names
    // accounts with. actor_id itself stays the internal key the join runs on. Same for
    // a.public_id — a.id orders the page and never leaves the server.
    private static final String ADMIN_SELECT = "select a.public_id, "
            + "u.public_id as actor_public_id, "
            + "a.actor_role, a.action, a.target_type, a.target_id, a.detail, a.ip, "
            + "a.created_at, u.email as actor_email, u.name as actor_name, "
            + ACTOR_ORG_NAME + " as org_name, "
            + "(select o.public_id from orgs o where o.id = " + AuditTargetInstitutions.verifiedIdSql() + ") as target_org_public_id, "
            + "a.target_org_name";

    private AuditLogViewResponse adminRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new AuditLogViewResponse(rs.getObject("public_id", UUID.class),
                rs.getObject("actor_public_id", UUID.class), rs.getString("actor_email"),
                rs.getString("actor_name"), rs.getString("actor_role"),
                rs.getString("action"), rs.getString("target_type"),
                rs.getString("target_id"),
                detailOf(rs.getString("detail")), rs.getString("ip"),
                rs.getString("org_name"),
                rs.getObject("target_org_public_id", UUID.class), rs.getString("target_org_name"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    /** Scope and filters shared by the offset and keyset admin listings. */
    private AdminFilter adminFilter(AuthenticatedUser actor, String actorEmail, UUID actorId,
            String action, String targetType, String targetId, LocalDate from, LocalDate to,
            UUID orgId, UUID targetOrgId) {
        OrgScope scope = scopeOrgId(actor, orgId);
        StringBuilder where = new StringBuilder(" where 1 = 1");
        List<Object> params = new ArrayList<>();
        if (!scope.isUnrestricted()) {
            // Unknown historical targets remain SYS-only; an actor's current relationships grant nothing.
            where.append(" and ").append(scope.inList(AuditTargetInstitutions.verifiedIdSql()));
            params.addAll(scope.orgIds());
        }
        if (actorEmail != null && !actorEmail.isBlank()) {
            where.append(" and u.email = ?"); // citext — case-insensitive
            params.add(actorEmail.strip());
        }
        if (actorId != null) {
            where.append(" and u.public_id = ?");
            params.add(actorId);
        }
        if (targetOrgId != null) {
            where.append(" and ").append(AuditTargetInstitutions.verifiedIdSql())
                    .append(" = (select id from orgs where public_id = ?)");
            params.add(targetOrgId);
        }
        if (targetType != null && !targetType.isBlank()) {
            where.append(" and a.target_type = ?");
            params.add(targetType.strip());
        }
        if (targetId != null && !targetId.isBlank()) {
            where.append(" and a.target_id::text = ?");
            params.add(targetId.strip());
        }
        appendFilters(where, params, "a", action, from, to);
        return new AdminFilter(where.toString(), params);
    }

    // ── shared pieces ──────────────────────────────────────────────────────

    private void appendFilters(StringBuilder where, List<Object> params, String alias,
            String action, LocalDate from, LocalDate to) {
        if (action != null && !action.isBlank()) {
            where.append(" and ").append(alias).append(".action = ?");
            params.add(action.strip());
        }
        if (from != null) {
            where.append(" and ").append(alias).append(".created_at >= ?");
            params.add(Timestamp.from(from.atStartOfDay(KST).toInstant()));
        }
        if (to != null) {
            // inclusive KST day: everything before the next day's 00:00
            where.append(" and ").append(alias).append(".created_at < ?");
            params.add(Timestamp.from(to.plusDays(1).atStartOfDay(KST).toInstant()));
        }
    }

    private long queryCount(String sql, List<Object> params) {
        Long total = jdbcTemplate.queryForObject(sql, Long.class, params.toArray());
        return total != null ? total : 0;
    }

    private static <T> PageResponse<T> pageOf(List<T> content, int page, int size, long total) {
        int totalPages = size > 0 ? (int) Math.ceil((double) total / size) : 0;
        return new PageResponse<>(content, page, size, total, totalPages);
    }

    private JsonNode detailOf(String detailJson) {
        return detailJson != null ? objectMapper.readTree(detailJson) : null;
    }

    /**
     * Sensitive audit visibility comes from its exact institution work sources,
     * never a display role or generic readable/operated institution set.
     */
    private OrgScope scopeOrgId(AuthenticatedUser actor, UUID orgId) {
        Long requested = orgId == null ? null : jdbcTemplate.query(
                "select id from orgs where public_id = ?",
                rs -> rs.next() ? rs.getLong(1) : null, orgId);
        if (actor.role().isSysTier()) {
            return orgId != null && requested == null ? OrgScope.nothing() : OrgScope.of(requested);
        }
        List<Long> allowed = authorization.sources(actor, InstitutionWork.INSTITUTION_AUDIT_READ).stream()
                .flatMap(source -> jdbcTemplate.query("select id from orgs where public_id=?",
                        (rs, row) -> rs.getLong(1), source.source().institutionId()).stream())
                .distinct().toList();
        if (allowed.isEmpty()) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.ACCESS_DENIED,
                    "접근 권한이 없어요", "기관 감사 기록을 조회할 권한이 없어요.");
        }
        if (orgId != null) {
            if (requested == null || !allowed.contains(requested)) {
                throw new ApiException(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND,
                        "리소스를 찾을 수 없어요", "해당 기관을 찾을 수 없어요.");
            }
            return OrgScope.of(requested);
        }
        return OrgScope.of(allowed);
    }
}
