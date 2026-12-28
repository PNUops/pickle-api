package kr.ac.pusan.pickle.audit;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.LocalDate;
import java.util.UUID;
import kr.ac.pusan.pickle.audit.dto.AuditLogViewResponse;
import kr.ac.pusan.pickle.common.web.CursorPageResponse;
import kr.ac.pusan.pickle.common.web.PageResponse;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Sensitive institution audit. Coarse role admission is separate from explicit audit
 * work on the verified immutable target institution. Unknown legacy targets remain
 * system-only; an actor's current affiliations never redefine historical scope.
 */
@RestController
@RequestMapping("/api/v1/admin/audit")
@PreAuthorize("hasAnyRole('ORG_ADMIN', 'ORG_MANAGER', 'SYS_ADMIN', 'SYS_MANAGER')")
public class AdminAuditController {

    private final AuditQueryService auditQueryService;

    public AdminAuditController(AuditQueryService auditQueryService) {
        this.auditQueryService = auditQueryService;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ORG_VIEWER', 'ORG_MANAGER', 'ORG_ADMIN', 'SYS_VIEWER', 'SYS_MANAGER', 'SYS_ADMIN')")
    public PageResponse<AuditLogViewResponse> listAuditLogs(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(required = false) UUID actorId,
            @RequestParam(required = false) String actorEmail,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String targetId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate to,
            @RequestParam(required = false) UUID orgId,
            @RequestParam(required = false) UUID targetOrgId,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return auditQueryService.adminAudit(principal, actorId, actorEmail, action, targetType,
                targetId, from, to, orgId, targetOrgId, page, size);
    }

    /**
     * Keyset listing for the ever-growing log: no duplicates across pages and cheap
     * at depth. Same scope and filters as the offset listing.
     */
    @GetMapping("/cursor")
    @PreAuthorize("hasAnyRole('ORG_VIEWER', 'ORG_MANAGER', 'ORG_ADMIN', 'SYS_VIEWER', 'SYS_MANAGER', 'SYS_ADMIN')")
    @Operation(operationId = "listAuditLogsByCursor", summary = "관리자 감사 로그 커서 조회",
            description = "페이지 번호 조회와 같은 범위와 필터를 쓰고, 기록 시각과 행 순서의 내림차순으로 읽어요. "
                    + "응답의 nextCursor를 다음 요청의 cursor로 넘기면 마지막 행 바로 뒤부터 이어 읽어요. "
                    + "페이지 사이에 같은 행이 다시 나오지 않아요. 전체 개수는 제공하지 않아요. "
                    + "cursor를 생략하거나 빈 값, 공백만 넘기면 가장 최근 행부터 읽어요. "
                    + "그 밖에 해석할 수 없거나 범위 밖의 cursor는 첫 페이지로 대신하지 않고 422로 거절해요. "
                    + "기록 시각은 트랜잭션 시작 시각이라 늦게 커밋된 행은 이미 읽은 페이지 위치에 들어갈 수 있고, "
                    + "최신 기록부터 다시 읽으면 보여요.")
    public CursorPageResponse<AuditLogViewResponse> listAuditLogsByCursor(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(required = false) UUID actorId,
            @RequestParam(required = false) String actorEmail,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String targetId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate to,
            @RequestParam(required = false) UUID orgId,
            @RequestParam(required = false) UUID targetOrgId,
            @Parameter(description = "이전 응답의 nextCursor 값이에요. 생략하거나 빈 값, 공백만 넘기면 가장 최근 행부터 읽어요.")
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return auditQueryService.adminAuditByCursor(principal, actorId, actorEmail, action,
                targetType, targetId, from, to, orgId, targetOrgId, cursor, size);
    }
}
