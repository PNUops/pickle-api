package kr.ac.pusan.pickle.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Every course workspace in the caller's scope, with one usage line each. */
public record AdminCourseReportListResponse(
        Instant generatedAt,
        String timezone,
        LocalDate from,
        LocalDate to,
        int days,
        @Schema(description = "모든 키의 금액을 볼 수 있을 때만 true. false면 금액 필드는 모두 null이에요.")
        boolean financeVisible,
        List<CourseReportSummary> courses) {

    /** One course workspace over the requested window. */
    public record CourseReportSummary(
            UUID workspaceId,
            String name,
            @Schema(description = "워크스페이스 소유자(담당 교수 등) 이름")
            List<String> ownerNames,
            @Schema(description = "LLM 키나 VM을 가진 학생 수")
            long students,
            @Schema(description = "기간 안에 LLM을 한 번 이상 쓴 학생 수")
            long activeStudents,
            long requests,
            long inputTokens,
            long outputTokens,
            @Schema(description = "기간 안 요청별 보고 금액(USD) 합계. 금액을 볼 수 없으면 null")
            @Nullable BigDecimal costUsd,
            long vmCount,
            long runningVmCount,
            long vcpu,
            long memoryMb,
            @Schema(description = "마지막으로 LLM을 쓴 날(KST). 기록이 없으면 null")
            @Nullable LocalDate lastUsedDay) {
    }
}
