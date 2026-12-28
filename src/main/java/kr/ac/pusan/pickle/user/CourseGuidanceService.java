package kr.ac.pusan.pickle.user;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.time.Clock;
import kr.ac.pusan.pickle.access.ResourceAccessResolver;
import kr.ac.pusan.pickle.access.ResourceRole;
import kr.ac.pusan.pickle.access.ResourceType;
import kr.ac.pusan.pickle.common.error.ApiException;
import kr.ac.pusan.pickle.common.error.FieldValidationError;
import kr.ac.pusan.pickle.common.web.PageResponse;
import kr.ac.pusan.pickle.llm.LlmApiKey;
import kr.ac.pusan.pickle.llm.LlmApiKeyRepository;
import kr.ac.pusan.pickle.llm.LlmApiKeyStatus;
import kr.ac.pusan.pickle.request.RequestRecipientStatus;
import kr.ac.pusan.pickle.request.RequestStatus;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.security.institution.InstitutionActorProvider;
import kr.ac.pusan.pickle.user.dto.CourseGuidanceResponse;
import kr.ac.pusan.pickle.user.dto.CourseGuidanceResponse.Action;
import kr.ac.pusan.pickle.user.dto.CourseGuidanceResponse.CourseGuidanceCourse;
import kr.ac.pusan.pickle.user.dto.CourseGuidanceResponse.CourseGuidanceReservation;
import kr.ac.pusan.pickle.user.dto.CourseGuidanceResponse.CourseGuidanceResource;
import kr.ac.pusan.pickle.user.dto.CourseGuidanceResponse.PaidProvisioningState;
import kr.ac.pusan.pickle.vm.Vm;
import kr.ac.pusan.pickle.vm.VmRepository;
import kr.ac.pusan.pickle.workspace.WorkspaceKind;
import kr.ac.pusan.pickle.workspace.WorkspaceMemberRole;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Personal current-course reads; institution and system roles never widen the account predicate. */
@Service
public class CourseGuidanceService {
    private static final String RECIPIENT_SCOPE = """
              from request_recipients rr
              join requests r on r.id = rr.request_id
              join workspaces w on w.id = r.workspace_id
              join workspace_members wm on wm.workspace_id = w.id and wm.user_id = rr.user_id
              join users u on u.id = rr.user_id
             where rr.user_id = ? and u.status = 'ACTIVE'
               and w.kind = 'COURSE' and w.deleted_at is null
               and r.resource_type in ('VM', 'LLM_API_KEY')
            """;

    private final JdbcTemplate jdbc;
    private final InstitutionActorProvider actors;
    private final ResourceAccessResolver access;
    private final VmRepository vms;
    private final LlmApiKeyRepository keys;
    private final Clock clock;

    public CourseGuidanceService(JdbcTemplate jdbc, InstitutionActorProvider actors,
            ResourceAccessResolver access, VmRepository vms, LlmApiKeyRepository keys, Clock clock) {
        this.jdbc = jdbc;
        this.actors = actors;
        this.access = access;
        this.vms = vms;
        this.keys = keys;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public CourseGuidanceResponse get(AuthenticatedUser principal, int page, int size) {
        AuthenticatedUser actor = actors.reloadCurrent(principal);
        validatePage(page, size);
        List<CourseGuidanceCourse> courses = jdbc.query("""
                select w.public_id, w.name, wm.role::text
                  from workspace_members wm join workspaces w on w.id = wm.workspace_id
                  join users u on u.id = wm.user_id
                 where wm.user_id = ? and u.status = 'ACTIVE'
                   and w.kind = 'COURSE' and w.deleted_at is null
                 order by w.id desc
                """, (rs, index) -> new CourseGuidanceCourse(rs.getObject("public_id", UUID.class), rs.getString("name"),
                        WorkspaceKind.COURSE, WorkspaceMemberRole.valueOf(rs.getString("role"))), actor.id());
        long total = Objects.requireNonNull(jdbc.queryForObject("select count(*) " + RECIPIENT_SCOPE,
                Long.class, actor.id()));
        List<RecipientRow> rows = jdbc.query("""
                select rr.public_id, rr.resource_id, rr.status as recipient_status,
                       r.id as request_id, r.workspace_id, r.resource_type::text,
                       r.status::text as request_status, r.display_name, w.public_id as workspace_public_id
                """ + RECIPIENT_SCOPE + " order by rr.id desc limit ? offset ?",
                (rs, index) -> new RecipientRow(rs.getObject("public_id", UUID.class), rs.getLong("request_id"),
                        rs.getLong("workspace_id"), rs.getObject("workspace_public_id", UUID.class),
                        ResourceType.valueOf(rs.getString("resource_type")), rs.getString("display_name"),
                        RequestStatus.valueOf(rs.getString("request_status")),
                        RequestRecipientStatus.valueOf(rs.getString("recipient_status")),
                        rs.getObject("resource_id", Long.class)), actor.id(), size, (long) page * size);
        Map<Long, Vm> vmRows = vms.findAllById(resourceIds(rows, ResourceType.VM)).stream()
                .collect(Collectors.toMap(Vm::getId, Function.identity()));
        Map<Long, LlmApiKey> keyRows = keys.findAllById(resourceIds(rows, ResourceType.LLM_API_KEY)).stream()
                .collect(Collectors.toMap(LlmApiKey::getId, Function.identity()));
        List<CourseGuidanceReservation> reservations = rows.stream().map(row -> project(actor, row, vmRows, keyRows)).toList();
        int pages = (int) Math.min(Integer.MAX_VALUE, (total + size - 1) / size);
        return new CourseGuidanceResponse(courses, new PageResponse<>(reservations, page, size, total, pages));
    }

    private CourseGuidanceReservation project(AuthenticatedUser actor, RecipientRow row, Map<Long, Vm> vmRows,
            Map<Long, LlmApiKey> keyRows) {
        CourseGuidanceResource resource = null;
        Action action = null;
        if (row.resourceId() != null && row.type() == ResourceType.VM) {
            Vm vm = vmRows.get(row.resourceId());
            if (vm != null && Objects.equals(vm.getRequestId(), row.requestId())
                    && Objects.equals(vm.getWorkspaceId(), row.workspaceId())
                    && access.standing(ResourceType.VM, vm.getId(), vm.getWorkspaceId(), actor.id()).role() != null) {
                resource = new CourseGuidanceResource(vm.getPublicId(), vm.getName(), vm.getStatus(), null, null);
                action = Action.OPEN_RESOURCE;
            }
        } else if (row.resourceId() != null && row.type() == ResourceType.LLM_API_KEY) {
            LlmApiKey key = keyRows.get(row.resourceId());
            if (key != null && Objects.equals(key.getRequestId(), row.requestId())
                    && Objects.equals(key.getWorkspaceId(), row.workspaceId())) {
                var standing = access.standing(ResourceType.LLM_API_KEY, key.getId(), key.getWorkspaceId(), actor.id());
                if (standing.role() != null) {
                    LlmApiKeyStatus status = key.effectiveStatus(clock.instant());
                    resource = new CourseGuidanceResource(key.getPublicId(), key.getName(), null, status,
                            key.isCreditAxisConnected() ? PaidProvisioningState.CONNECTED : PaidProvisioningState.NOT_CONNECTED);
                    action = standing.atLeast(ResourceRole.OWNER) && status == LlmApiKeyStatus.PENDING
                            ? Action.ISSUE_KEY : Action.OPEN_RESOURCE;
                }
            }
        }
        return new CourseGuidanceReservation(row.id(), row.workspacePublicId(), row.type(), row.displayName(),
                row.requestStatus(), row.status(), resource, resource != null, action);
    }

    private static List<Long> resourceIds(List<RecipientRow> rows, ResourceType type) {
        return rows.stream().filter(row -> row.type() == type).map(RecipientRow::resourceId)
                .filter(Objects::nonNull).distinct().toList();
    }

    private static void validatePage(int page, int size) {
        List<FieldValidationError> errors = new ArrayList<>();
        if (page < 0) { errors.add(new FieldValidationError("page", "페이지는 0 이상으로 입력해 주세요.")); }
        if (size < 1 || size > 100) { errors.add(new FieldValidationError("size", "페이지 크기는 1~100으로 입력해 주세요.")); }
        if (!errors.isEmpty()) { throw ApiException.validationFailed(errors); }
    }

    private record RecipientRow(UUID id, long requestId, long workspaceId, UUID workspacePublicId,
            ResourceType type, String displayName, RequestStatus requestStatus, RequestRecipientStatus status,
            @Nullable Long resourceId) { }
}
