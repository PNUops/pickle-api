package kr.ac.pusan.pickle.admin;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.UUID;
import kr.ac.pusan.pickle.admin.dto.AdminLlmPerformanceResponse;
import kr.ac.pusan.pickle.admin.dto.AdminLlmUsageResponse;
import kr.ac.pusan.pickle.admin.dto.LlmConsumerSort;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import org.jspecify.annotations.Nullable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Scope-aware administrator demand, consumers, limit review and data quality. */
@Tag(name = "admin", description = "관리자 API")
@RestController
@RequestMapping("/api/v1/admin/llm/usage")
@PreAuthorize("hasAnyRole('ORG_VIEWER', 'ORG_MANAGER', 'ORG_ADMIN', "
        + "'SYS_VIEWER', 'SYS_MANAGER', 'SYS_ADMIN')")
public class AdminLlmUsageController {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(AdminLlmUsageController.class);

    static final String CSV_MEDIA_TYPE = "text/csv;charset=UTF-8";

    private final AdminLlmUsageService service;
    private final AdminLlmUsageExportService exportService;

    public AdminLlmUsageController(AdminLlmUsageService service,
            AdminLlmUsageExportService exportService) {
        this.service = service;
        this.exportService = exportService;
    }

    @GetMapping("/export")
    @Operation(operationId = "exportAdminLlmUsage", summary = "관리자 LLM 사용량 CSV 내보내기",
            description = "KST 일별 rollup을 일자, 기관, 공개 모델별 행으로 내려받아요. "
                    + "기간은 시작일과 종료일을 포함해 최대 366일이고 종료일은 오늘(KST)까지 선택할 수 있어요. "
                    + "조회 범위와 금액 열 마스킹은 사용량 통계와 같아요. "
                    + "금액을 읽을 수 없거나 가격이 매겨진 요청이 없는 행의 금액 열은 비어 있어요. "
                    + "응답은 UTF-8 BOM으로 시작하고 서버에 모아 두지 않고 스트리밍해요.")
    @ApiResponse(responseCode = "200", description = "CSV 파일",
            content = @Content(mediaType = "text/csv",
                    schema = @Schema(type = "string", format = "binary")))
    public void export(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Parameter(description = "시작일이에요(KST, 포함).", required = true)
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate from,
            @Parameter(description = "종료일이에요(KST, 포함).", required = true)
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate to,
            @Parameter(description = "조회할 기관이에요. 기관 계층에서는 맡은 기관만 지정할 수 있어요.")
            @RequestParam(required = false) UUID orgId,
            @Parameter(description = "행을 key 단계로 좁힐 workspace 공개 ID")
            @RequestParam(required = false) UUID workspaceId,
            @Parameter(description = "공개 모델 이름이에요. 지정하면 해당 모델의 행만 내보내요.")
            @RequestParam(required = false) String model,
            HttpServletResponse response) throws IOException {
        // Everything that can reject the request runs before the first header is
        // set, so a rejection still reaches the client as a problem body.
        AdminLlmUsageExportService.Export export = exportService.prepare(
                principal, from, to, orgId, workspaceId, model);
        response.setContentType(CSV_MEDIA_TYPE);
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                .filename("llm-usage-" + export.from() + "-" + export.to() + ".csv")
                .build().toString());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        Writer out = new BufferedWriter(new OutputStreamWriter(
                response.getOutputStream(), StandardCharsets.UTF_8));
        // Spreadsheet programs read a BOM-less CSV in the system code page and
        // break the Korean organisation names.
        out.write('\uFEFF');
        try {
            exportService.write(export, out);
        } catch (RuntimeException e) {
            if (!response.isCommitted()) {
                // Nothing has reached the client yet (the BOM and header are still
                // buffered), so drop the CSV headers and let the error handler send
                // an ordinary problem body instead of an empty attachment.
                response.reset();
                throw e;
            }
            // The status line is already sent and cannot change: the file ends
            // short. A client that stopped reading also lands here.
            log.warn("LLM usage export ended after the response was committed: {}",
                    e.toString());
        }
    }

    @GetMapping("/performance")
    @Operation(operationId = "getAdminLlmPerformance", summary = "관리자 LLM 활용 성과",
            description = "권한 범위에 보관 중인 요청과 토큰, 이용 기관과 워크스페이스, 키 수와 추이를 읽어요. "
                    + "기간을 생략하면 보관 중인 전체 일별 기록을 집계해요. 개인 이용자 수와 비용은 제공하지 않아요.")
    public AdminLlmPerformanceResponse performance(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestParam(required = false) UUID orgId,
            @RequestParam(required = false) UUID workspaceId,
            @Parameter(description = "7, 30, 90 중 선택해요. 생략하면 전체 기간이에요.")
            @RequestParam(required = false) @Nullable Integer days) {
        return service.performance(principal, orgId, workspaceId, days);
    }

    @GetMapping
    @Operation(operationId = "getAdminLlmUsage", summary = "관리자 LLM 사용량 통계",
            description = "DB에 저장된 rollup과 usage event, vendor meter cache, gateway "
                    + "자기보고를 읽어 수요와 소비처, 한도 검토, 데이터 신뢰도를 제공해요. "
                    + "조회 과정에서 gateway나 vendor를 직접 호출하지 않아요.")
    public AdminLlmUsageResponse usage(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @Parameter(description = "조회할 기관이에요. 기관 계층에서는 맡은 기관만 지정할 수 있어요.")
            @RequestParam(required = false) UUID orgId,
            @Parameter(description = "소비처를 key 단계로 좁힐 workspace 공개 ID")
            @RequestParam(required = false) UUID workspaceId,
            @Parameter(description = "일별 추이와 소비처 기간. 7, 30, 90 중 하나")
            @RequestParam(defaultValue = "7") int days,
            @Parameter(description = "소비처와 한도 검토가 각각 반환할 최대 행 수")
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int top,
            @RequestParam(defaultValue = "0") @Min(0) int consumerPage,
            @RequestParam(required = false) @Min(1) @Max(100) Integer consumerSize,
            @RequestParam(defaultValue = "REQUESTS_DESC") LlmConsumerSort consumerSort,
            @RequestParam(defaultValue = "0") @Min(0) int reviewPage,
            @RequestParam(required = false) @Min(1) @Max(100) Integer reviewSize) {
        return service.get(principal, orgId, workspaceId, days, top, consumerPage,
                consumerSize == null ? top : consumerSize, consumerSort, reviewPage,
                reviewSize == null ? top : reviewSize);
    }
}
