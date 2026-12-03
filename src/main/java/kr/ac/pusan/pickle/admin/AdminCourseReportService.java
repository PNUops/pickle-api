package kr.ac.pusan.pickle.admin;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import kr.ac.pusan.pickle.admin.dto.AdminCourseReportListResponse;
import kr.ac.pusan.pickle.admin.dto.AdminCourseReportListResponse.CourseReportSummary;
import kr.ac.pusan.pickle.admin.dto.AdminCourseReportResponse;
import kr.ac.pusan.pickle.admin.dto.AdminCourseReportResponse.CourseReportDay;
import kr.ac.pusan.pickle.admin.dto.AdminCourseReportResponse.CourseReportStudent;
import kr.ac.pusan.pickle.admin.dto.AdminCourseReportResponse.CourseReportTotals;
import kr.ac.pusan.pickle.common.error.ApiException;
import kr.ac.pusan.pickle.common.error.ErrorCodes;
import kr.ac.pusan.pickle.common.error.FieldValidationError;
import kr.ac.pusan.pickle.config.ClockConfig;
import kr.ac.pusan.pickle.orgs.Org;
import kr.ac.pusan.pickle.orgs.OrgRepository;
import kr.ac.pusan.pickle.orgs.OrgScope;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.security.institution.InstitutionResourceQueries;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Per-course usage report: who in a course workspace used how much LLM and
 * which VMs they hold.
 *
 * <p>Reads the same key rows and organisation scope as the LLM usage page
 * ({@link InstitutionLlmQueryAccess}), so a caller sees here exactly the keys
 * they already see there. VMs follow the VM metadata read sources. Money is
 * shown only when every key in the answer passes the aggregate money rule;
 * a partial sum would read as the whole.
 */
@Service
public class AdminCourseReportService {

    static final String TIMEZONE = "Asia/Seoul";

    private static final Set<String> ACTIVE_KEY_STATUSES = Set.of("PENDING", "ACTIVE", "SUSPENDED");

    private final JdbcTemplate jdbc;
    private final OrgRepository orgRepository;
    private final InstitutionLlmQueryAccess llmQueries;
    private final InstitutionResourceQueries resourceQueries;
    private final Clock clock;

    public AdminCourseReportService(JdbcTemplate jdbc, OrgRepository orgRepository,
            InstitutionLlmQueryAccess llmQueries, InstitutionResourceQueries resourceQueries, Clock clock) {
        this.jdbc = jdbc;
        this.orgRepository = orgRepository;
        this.llmQueries = llmQueries;
        this.resourceQueries = resourceQueries;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AdminCourseReportListResponse list(AuthenticatedUser actor, @Nullable UUID orgId, int days) {
        Window window = window(days);
        Scope scope = scope(actor, orgId);
        List<KeyRow> keys = keyRows(scope, null, window);
        List<VmRow> vms = vmRows(scope, null);
        boolean finance = financeVisible(actor, keys);

        Map<Long, CourseAcc> courses = new LinkedHashMap<>();
        for (KeyRow key : keys) {
            courses.computeIfAbsent(key.workspaceId(), id -> new CourseAcc(key.workspacePublicId(), key.workspaceName()))
                    .addKey(key);
        }
        for (VmRow vm : vms) {
            courses.computeIfAbsent(vm.workspaceId(), id -> new CourseAcc(vm.workspacePublicId(), vm.workspaceName()))
                    .addVm(vm);
        }
        Map<Long, List<String>> owners = workspaceOwners(courses.keySet());
        List<CourseReportSummary> items = new ArrayList<>();
        courses.forEach((workspaceId, acc) -> items.add(new CourseReportSummary(acc.publicId, acc.name,
                owners.getOrDefault(workspaceId, List.of()), acc.students.size(), acc.activeStudents.size(),
                acc.requests, acc.inputTokens, acc.outputTokens, finance ? acc.cost : null,
                acc.vmCount, acc.runningVmCount, acc.vcpu, acc.memoryMb, acc.lastUsedDay)));
        items.sort(Comparator.comparingLong(CourseReportSummary::requests).reversed()
                .thenComparing(CourseReportSummary::name));
        return new AdminCourseReportListResponse(clock.instant(), TIMEZONE, window.from(), window.to(), days,
                finance, List.copyOf(items));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AdminCourseReportResponse get(AuthenticatedUser actor, UUID workspacePublicId,
            @Nullable UUID orgId, int days) {
        Window window = window(days);
        Scope scope = scope(actor, orgId);
        CourseWorkspace workspace = courseWorkspace(workspacePublicId);
        List<KeyRow> keys = keyRows(scope, workspace.id(), window);
        List<VmRow> vms = vmRows(scope, workspace.id());
        if (keys.isEmpty() && vms.isEmpty() && !linkedToScope(scope, workspace.id())) {
            throw notFound();
        }
        boolean finance = financeVisible(actor, keys);

        Map<Long, StudentAcc> students = new LinkedHashMap<>();
        CourseAcc course = new CourseAcc(workspace.publicId(), workspace.name());
        for (KeyRow key : keys) {
            course.addKey(key);
            students.computeIfAbsent(key.ownerId(), id -> new StudentAcc(key.ownerPublicId(), key.ownerName()))
                    .addKey(key);
        }
        for (VmRow vm : vms) {
            course.addVm(vm);
            students.computeIfAbsent(vm.ownerId(), id -> new StudentAcc(vm.ownerPublicId(), vm.ownerName()))
                    .addVm(vm);
        }
        List<CourseReportStudent> rows = new ArrayList<>();
        students.values().forEach(acc -> rows.add(acc.toResponse(finance)));
        rows.sort(Comparator.comparing((CourseReportStudent row) -> row.userId() == null)
                .thenComparing(Comparator.comparingLong(CourseReportStudent::requests).reversed())
                .thenComparing(row -> Objects.requireNonNullElse(row.name(), "")));

        BigDecimal creditLimit = null;
        BigDecimal creditUsage = null;
        if (finance) {
            for (StudentAcc acc : students.values()) {
                creditLimit = add(creditLimit, acc.creditLimit);
                creditUsage = add(creditUsage, acc.creditUsage);
            }
        }
        CourseReportTotals totals = new CourseReportTotals(course.students.size(), course.activeStudents.size(),
                course.requests, course.inputTokens, course.outputTokens, finance ? course.cost : null,
                creditLimit, creditUsage, course.vmCount, course.runningVmCount, course.vcpu, course.memoryMb);
        return new AdminCourseReportResponse(clock.instant(), TIMEZONE, window.from(), window.to(), days, finance,
                workspace.publicId(), workspace.name(),
                workspaceOwners(Set.of(workspace.id())).getOrDefault(workspace.id(), List.of()),
                totals, daily(keys, window, finance), List.copyOf(rows));
    }

    // ---------------------------------------------------------------- scope

    private Scope scope(AuthenticatedUser actor, @Nullable UUID orgId) {
        if (!llmQueries.observationReader(actor)) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.ACCESS_DENIED,
                    "접근 권한이 없어요", "기관 LLM 관측 업무 권한이 필요해요.");
        }
        Long requested = orgId == null ? null : orgRepository.findByPublicId(orgId).map(Org::getId).orElse(null);
        return new Scope(actor, llmQueries.queryScope(actor, orgId, requested));
    }

    private Window window(int days) {
        if (days != 7 && days != 30 && days != 90) {
            throw ApiException.validationFailed(List.of(new FieldValidationError(
                    "days", "조회 기간은 7일, 30일, 90일 중에서 선택해 주세요.")));
        }
        LocalDate to = ClockConfig.todayKst(clock);
        return new Window(to.minusDays(days - 1L), to);
    }

    private CourseWorkspace courseWorkspace(UUID publicId) {
        List<CourseWorkspace> found = jdbc.query("""
                select w.id, w.public_id, w.name from workspaces w
                 where w.public_id = ? and w.kind = 'COURSE'::workspace_kind and w.deleted_at is null
                """, (rs, rowNum) -> new CourseWorkspace(rs.getLong("id"), rs.getObject("public_id", UUID.class),
                        rs.getString("name")), publicId);
        if (found.isEmpty()) {
            throw notFound();
        }
        return found.getFirst();
    }

    /** A course with no key or VM yet is still the caller's when one of its requests is. */
    private boolean linkedToScope(Scope scope, long workspaceId) {
        OrgScope orgs = scope.orgs();
        if (orgs.isUnrestricted()) {
            return true;
        }
        String array = orgs.arrayParam();
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from requests r where r.workspace_id = ? and "
                + orgs.guard("r.org_id") + ")", Boolean.class, workspaceId, array, array));
    }

    // ---------------------------------------------------------------- rows

    private List<KeyRow> keyRows(Scope scope, @Nullable Long workspaceId, Window window) {
        AuthenticatedUser actor = scope.actor();
        List<Object> args = new ArrayList<>();
        args.add(window.from());
        args.add(window.to());
        StringBuilder where = new StringBuilder(" where w.kind = 'COURSE'::workspace_kind and w.deleted_at is null and (")
                .append(llmQueries.observationKeyRows(actor)).append(")");
        if (!scope.orgs().isUnrestricted()) {
            where.append(" and ").append(scope.orgs().guard("k.org_id"));
            args.add(scope.orgs().arrayParam());
            args.add(scope.orgs().arrayParam());
        }
        if (workspaceId != null) {
            where.append(" and k.workspace_id = ?");
            args.add(workspaceId);
        }
        String sql = """
                with key_owner as (
                    select g.resource_id as key_id, min(g.user_id) as user_id
                      from resource_access_grants g
                     where g.resource_type = 'LLM_API_KEY'::resource_type
                       and g.role = 'OWNER'::resource_role and g.user_id is not null
                     group by g.resource_id
                ), usage as (
                    select d.key_id, sum(d.requests) as requests, sum(d.input_tokens) as input_tokens,
                           sum(d.output_tokens) as output_tokens, sum(d.cost_usd) as cost_usd
                      from llm_usage_daily d
                     where d.day >= ? and d.day <= ?
                     group by d.key_id
                ), last_use as (
                    select d.key_id, max(d.day) as last_day
                      from llm_usage_daily d
                     where d.requests > 0
                     group by d.key_id
                )
                select k.id, w.id as workspace_id, w.public_id as workspace_public_id, w.name as workspace_name,
                       k.status::text as status, k.expires_at, k.daily_tokens, k.quota_exhausted,
                       k.credit_limit, k.openrouter_usage,
                       (%s) as money,
                       u.id as owner_id, u.public_id as owner_public_id, u.name as owner_name,
                       coalesce(us.requests, 0) as requests, coalesce(us.input_tokens, 0) as input_tokens,
                       coalesce(us.output_tokens, 0) as output_tokens, us.cost_usd, lu.last_day
                  from llm_api_keys k
                  join workspaces w on w.id = k.workspace_id
                  left join key_owner ko on ko.key_id = k.id
                  left join users u on u.id = ko.user_id
                  left join usage us on us.key_id = k.id
                  left join last_use lu on lu.key_id = k.id
                """.formatted(llmQueries.moneyKeyRows(actor)) + where + " order by w.id, k.id";
        Instant now = clock.instant();
        return jdbc.query(sql, (rs, rowNum) -> {
            Instant expires = rs.getTimestamp("expires_at") == null ? null : rs.getTimestamp("expires_at").toInstant();
            boolean active = ACTIVE_KEY_STATUSES.contains(rs.getString("status"))
                    && (expires == null || expires.isAfter(now));
            long dailyTokens = rs.getLong("daily_tokens");
            Long daily = rs.wasNull() ? null : dailyTokens;
            long ownerId = rs.getLong("owner_id");
            Long owner = rs.wasNull() ? null : ownerId;
            Date lastDay = rs.getDate("last_day");
            return new KeyRow(rs.getLong("id"), rs.getLong("workspace_id"),
                    rs.getObject("workspace_public_id", UUID.class), rs.getString("workspace_name"),
                    active, daily, rs.getBoolean("quota_exhausted"), rs.getBigDecimal("credit_limit"),
                    rs.getBigDecimal("openrouter_usage"), rs.getBoolean("money"), owner,
                    rs.getObject("owner_public_id", UUID.class), rs.getString("owner_name"),
                    rs.getLong("requests"), rs.getLong("input_tokens"), rs.getLong("output_tokens"),
                    rs.getBigDecimal("cost_usd"), lastDay == null ? null : lastDay.toLocalDate());
        }, args.toArray());
    }

    private List<VmRow> vmRows(Scope scope, @Nullable Long workspaceId) {
        List<Long> readable = resourceQueries.vmMetadata(scope.actor());
        if (readable.isEmpty()) {
            return List.of();
        }
        List<Object> args = new ArrayList<>();
        args.add(longArray(readable));
        StringBuilder where = new StringBuilder("""
                 where w.kind = 'COURSE'::workspace_kind and w.deleted_at is null
                   and v.status <> 'DELETED'::vm_status and v.id = any(?::bigint[])
                """);
        if (!scope.orgs().isUnrestricted()) {
            where.append(" and ").append(scope.orgs().guard("v.org_id"));
            args.add(scope.orgs().arrayParam());
            args.add(scope.orgs().arrayParam());
        }
        if (workspaceId != null) {
            where.append(" and v.workspace_id = ?");
            args.add(workspaceId);
        }
        String sql = """
                with vm_owner as (
                    select g.resource_id as vm_id, min(g.user_id) as user_id
                      from resource_access_grants g
                     where g.resource_type = 'VM'::resource_type
                       and g.role = 'OWNER'::resource_role and g.user_id is not null
                     group by g.resource_id
                )
                select v.id, w.id as workspace_id, w.public_id as workspace_public_id, w.name as workspace_name,
                       v.status::text as status, v.vcpu, v.memory_mb, v.disk_gb,
                       u.id as owner_id, u.public_id as owner_public_id, u.name as owner_name
                  from vms v
                  join workspaces w on w.id = v.workspace_id
                  left join vm_owner vo on vo.vm_id = v.id
                  left join users u on u.id = vo.user_id
                """ + where + " order by w.id, v.id";
        return jdbc.query(sql, (rs, rowNum) -> {
            long ownerId = rs.getLong("owner_id");
            Long owner = rs.wasNull() ? null : ownerId;
            return new VmRow(rs.getLong("id"), rs.getLong("workspace_id"),
                    rs.getObject("workspace_public_id", UUID.class), rs.getString("workspace_name"),
                    "RUNNING".equals(rs.getString("status")), rs.getLong("vcpu"), rs.getLong("memory_mb"),
                    rs.getLong("disk_gb"), owner, rs.getObject("owner_public_id", UUID.class),
                    rs.getString("owner_name"));
        }, args.toArray());
    }

    private List<CourseReportDay> daily(List<KeyRow> keys, Window window, boolean finance) {
        Map<LocalDate, CourseReportDay> byDay = new TreeMap<>();
        if (!keys.isEmpty()) {
            List<Long> ids = keys.stream().map(KeyRow::id).toList();
            jdbc.query("""
                    select d.day, sum(d.requests) as requests, sum(d.input_tokens) as input_tokens,
                           sum(d.output_tokens) as output_tokens, sum(d.cost_usd) as cost_usd
                      from llm_usage_daily d
                     where d.key_id = any(?::bigint[]) and d.day >= ? and d.day <= ?
                     group by d.day
                    """, rs -> {
                LocalDate day = rs.getDate("day").toLocalDate();
                byDay.put(day, new CourseReportDay(day, rs.getLong("requests"), rs.getLong("input_tokens"),
                        rs.getLong("output_tokens"), finance ? zeroIfNull(rs.getBigDecimal("cost_usd")) : null));
            }, longArray(ids), window.from(), window.to());
        }
        List<CourseReportDay> days = new ArrayList<>();
        for (LocalDate day = window.from(); !day.isAfter(window.to()); day = day.plusDays(1)) {
            days.add(byDay.getOrDefault(day, new CourseReportDay(day, 0, 0, 0, finance ? BigDecimal.ZERO : null)));
        }
        return List.copyOf(days);
    }

    private Map<Long, List<String>> workspaceOwners(Set<Long> workspaceIds) {
        Map<Long, List<String>> owners = new LinkedHashMap<>();
        if (workspaceIds.isEmpty()) {
            return owners;
        }
        jdbc.query("""
                select m.workspace_id, u.name from workspace_members m
                  join users u on u.id = m.user_id
                 where m.workspace_id = any(?::bigint[]) and m.role = 'OWNER'::workspace_member_role
                 order by m.workspace_id, u.name
                """, rs -> {
            owners.computeIfAbsent(rs.getLong("workspace_id"), id -> new ArrayList<>()).add(rs.getString("name"));
        }, longArray(List.copyOf(workspaceIds)));
        return owners;
    }

    private boolean financeVisible(AuthenticatedUser actor, List<KeyRow> keys) {
        return llmQueries.hasMoneySources(actor) && keys.stream().allMatch(KeyRow::money);
    }

    // ---------------------------------------------------------------- helpers

    private static String longArray(List<Long> ids) {
        StringBuilder literal = new StringBuilder("{");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                literal.append(',');
            }
            literal.append(ids.get(i).longValue());
        }
        return literal.append('}').toString();
    }

    private static @Nullable BigDecimal add(@Nullable BigDecimal total, @Nullable BigDecimal value) {
        if (value == null) {
            return total;
        }
        return total == null ? value : total.add(value);
    }

    private static BigDecimal zeroIfNull(@Nullable BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND,
                "리소스를 찾을 수 없어요", "해당 교과 워크스페이스를 찾을 수 없어요.");
    }

    private record Scope(AuthenticatedUser actor, OrgScope orgs) {
    }

    private record Window(LocalDate from, LocalDate to) {
    }

    private record CourseWorkspace(long id, UUID publicId, String name) {
    }

    private record KeyRow(long id, long workspaceId, UUID workspacePublicId, String workspaceName,
            boolean active, @Nullable Long dailyTokens, boolean quotaExhausted,
            @Nullable BigDecimal creditLimit, @Nullable BigDecimal creditUsage, boolean money,
            @Nullable Long ownerId, @Nullable UUID ownerPublicId, @Nullable String ownerName,
            long requests, long inputTokens, long outputTokens, @Nullable BigDecimal costUsd,
            @Nullable LocalDate lastUsedDay) {
    }

    private record VmRow(long id, long workspaceId, UUID workspacePublicId, String workspaceName,
            boolean running, long vcpu, long memoryMb, long diskGb,
            @Nullable Long ownerId, @Nullable UUID ownerPublicId, @Nullable String ownerName) {
    }

    /** Running totals for one course. */
    private static final class CourseAcc {
        private final UUID publicId;
        private final String name;
        private final Set<Long> students = new HashSet<>();
        private final Set<Long> activeStudents = new HashSet<>();
        private long requests;
        private long inputTokens;
        private long outputTokens;
        private BigDecimal cost = BigDecimal.ZERO;
        private long vmCount;
        private long runningVmCount;
        private long vcpu;
        private long memoryMb;
        private @Nullable LocalDate lastUsedDay;

        CourseAcc(UUID publicId, String name) {
            this.publicId = publicId;
            this.name = name;
        }

        void addKey(KeyRow key) {
            if (key.ownerId() != null) {
                students.add(key.ownerId());
                if (key.requests() > 0) {
                    activeStudents.add(key.ownerId());
                }
            }
            requests += key.requests();
            inputTokens += key.inputTokens();
            outputTokens += key.outputTokens();
            cost = cost.add(zeroIfNull(key.costUsd()));
            if (key.lastUsedDay() != null && (lastUsedDay == null || key.lastUsedDay().isAfter(lastUsedDay))) {
                lastUsedDay = key.lastUsedDay();
            }
        }

        void addVm(VmRow vm) {
            if (vm.ownerId() != null) {
                students.add(vm.ownerId());
            }
            vmCount++;
            if (vm.running()) {
                runningVmCount++;
            }
            vcpu += vm.vcpu();
            memoryMb += vm.memoryMb();
        }
    }

    /** Running totals for one student, or for the resources nobody owns. */
    private static final class StudentAcc {
        private final @Nullable UUID publicId;
        private final @Nullable String name;
        private int keyCount;
        private int activeKeyCount;
        private long requests;
        private long inputTokens;
        private long outputTokens;
        private BigDecimal cost = BigDecimal.ZERO;
        private @Nullable Long dailyTokens;
        private boolean quotaExhausted;
        private @Nullable BigDecimal creditLimit;
        private @Nullable BigDecimal creditUsage;
        private @Nullable LocalDate lastUsedDay;
        private int vmCount;
        private int runningVmCount;
        private long vcpu;
        private long memoryMb;
        private long diskGb;

        StudentAcc(@Nullable UUID publicId, @Nullable String name) {
            this.publicId = publicId;
            this.name = name;
        }

        void addKey(KeyRow key) {
            keyCount++;
            requests += key.requests();
            inputTokens += key.inputTokens();
            outputTokens += key.outputTokens();
            cost = cost.add(zeroIfNull(key.costUsd()));
            if (key.lastUsedDay() != null && (lastUsedDay == null || key.lastUsedDay().isAfter(lastUsedDay))) {
                lastUsedDay = key.lastUsedDay();
            }
            if (!key.active()) {
                return;
            }
            activeKeyCount++;
            if (key.dailyTokens() != null && (dailyTokens == null || key.dailyTokens() < dailyTokens)) {
                dailyTokens = key.dailyTokens();
            }
            quotaExhausted |= key.quotaExhausted();
            if (key.creditLimit() != null && key.creditLimit().signum() > 0) {
                creditLimit = add(creditLimit, key.creditLimit());
                creditUsage = add(creditUsage, zeroIfNull(key.creditUsage()));
            }
        }

        void addVm(VmRow vm) {
            vmCount++;
            if (vm.running()) {
                runningVmCount++;
            }
            vcpu += vm.vcpu();
            memoryMb += vm.memoryMb();
            diskGb += vm.diskGb();
        }

        CourseReportStudent toResponse(boolean finance) {
            return new CourseReportStudent(publicId, name, keyCount, activeKeyCount, requests, inputTokens,
                    outputTokens, finance ? cost : null, dailyTokens, quotaExhausted,
                    finance ? creditLimit : null, finance ? creditUsage : null, lastUsedDay,
                    vmCount, runningVmCount, vcpu, memoryMb, diskGb);
        }
    }
}
