package kr.ac.pusan.pickle.admin;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import kr.ac.pusan.pickle.admin.dto.AdminCourseReportListResponse;
import kr.ac.pusan.pickle.admin.dto.AdminCourseReportResponse;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Course (교과) workspace usage report for administrators. */
@Tag(name = "admin", description = "관리자 API")
@RestController
@RequestMapping("/api/v1/admin/course-reports")
@PreAuthorize("hasAnyRole('ORG_VIEWER', 'ORG_MANAGER', 'ORG_ADMIN', "
        + "'SYS_VIEWER', 'SYS_MANAGER', 'SYS_ADMIN')")
public class AdminCourseReportController {

    private final AdminCourseReportService service;

    public AdminCourseReportController(AdminCourseReportService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(operationId = "listAdminCourseReports", summary = "교과 워크스페이스 사용 리포트 목록",
            description = "권한 범위의 교과 워크스페이스마다 기간 LLM 사용량과 학생 수, VM 현황을 한 줄로 읽어요. "
                    + "LLM 사용량 화면과 같은 키 범위를 따르고, 모든 키의 금액을 볼 수 있을 때만 금액을 채워요.")
    public AdminCourseReportListResponse list(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Parameter(description = "조회할 기관이에요. 기관 계층에서는 맡은 기관만 지정할 수 있어요.")
            @RequestParam(required = false) UUID orgId,
            @Parameter(description = "조회 기간. 7, 30, 90 중 하나")
            @RequestParam(defaultValue = "7") int days) {
        return service.list(principal, orgId, days);
    }

    @GetMapping("/{workspaceId}")
    @Operation(operationId = "getAdminCourseReport", summary = "교과 워크스페이스 사용 리포트",
            description = "교과 워크스페이스 하나의 기간 합계와 일별 추이, 학생별 LLM 사용량과 한도, 보유 VM을 읽어요. "
                    + "학생은 키와 VM의 소유자 기준이에요.")
    public AdminCourseReportResponse get(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable UUID workspaceId,
            @Parameter(description = "조회할 기관이에요. 기관 계층에서는 맡은 기관만 지정할 수 있어요.")
            @RequestParam(required = false) UUID orgId,
            @Parameter(description = "조회 기간. 7, 30, 90 중 하나")
            @RequestParam(defaultValue = "7") int days) {
        return service.get(principal, workspaceId, orgId, days);
    }
}
