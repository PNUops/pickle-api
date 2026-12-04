package kr.ac.pusan.pickle.admin;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import kr.ac.pusan.pickle.admin.dto.AdminLiveRequestsResponse;
import kr.ac.pusan.pickle.admin.dto.AdminLiveUsageResponse;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.vm.dto.VmMetricsResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Live LLM and VM usage for administrators. */
@Tag(name = "admin", description = "관리자 API")
@RestController
@RequestMapping("/api/v1/admin/live-usage")
@PreAuthorize("hasAnyRole('ORG_VIEWER', 'ORG_MANAGER', 'ORG_ADMIN', "
        + "'SYS_VIEWER', 'SYS_MANAGER', 'SYS_ADMIN')")
public class AdminLiveUsageController {

    private final AdminLiveUsageService service;

    public AdminLiveUsageController(AdminLiveUsageService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(operationId = "getAdminLiveUsage", summary = "관리자 실시간 현황",
            description = "최근 60분의 LLM 요청과 지금 켜져 있는 VM의 CPU, 메모리 사용률을 읽어요. "
                    + "LLM은 LLM 사용량 화면과 같은 키 범위를, VM은 VM 조회 범위를 따라요. "
                    + "LLM 요청은 끝난 뒤에 기록되고, VM 사용률은 하이퍼바이저에서 최대 10초 전 값을 읽어요.")
    public AdminLiveUsageResponse get(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Parameter(description = "조회할 기관이에요. 기관 계층에서는 맡은 기관만 지정할 수 있어요.")
            @RequestParam(required = false) UUID orgId) {
        return service.get(principal, orgId);
    }

    @GetMapping("/vms/{vmId}/metrics")
    @Operation(operationId = "getAdminLiveVmMetrics", summary = "실시간 현황 VM 1시간 사용량",
            description = "실시간 현황에서 고른 VM의 최근 1시간 CPU, 메모리, 네트워크, 디스크 사용량이에요. "
                    + "실시간 현황과 같은 권한과 VM 조회 범위를 따라요. 하이퍼바이저에 물어볼 수 없으면 503이에요.")
    public VmMetricsResponse vmMetrics(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @PathVariable UUID vmId,
            @Parameter(description = "조회할 기관이에요. 기관 계층에서는 맡은 기관만 지정할 수 있어요.")
            @RequestParam(required = false) UUID orgId) {
        return service.vmMetrics(principal, vmId, orgId);
    }

    @GetMapping("/requests")
    @Operation(operationId = "listAdminLiveRequests", summary = "실시간 현황 최근 LLM 요청",
            description = "한 사람이 한 워크스페이스에서 최근 60분 동안 보낸 LLM 요청을 최근 것부터 최대 30건 읽어요. "
                    + "userId를 비우면 소유자가 없는 키의 요청이에요. LLM 사용량 화면과 같은 키 범위를 따라요.")
    public AdminLiveRequestsResponse requests(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Parameter(description = "워크스페이스") @RequestParam UUID workspaceId,
            @Parameter(description = "키 소유자. 비우면 소유자가 없는 키예요.")
            @RequestParam(required = false) UUID userId,
            @Parameter(description = "조회할 기관이에요. 기관 계층에서는 맡은 기관만 지정할 수 있어요.")
            @RequestParam(required = false) UUID orgId) {
        return service.requests(principal, workspaceId, userId, orgId);
    }
}
