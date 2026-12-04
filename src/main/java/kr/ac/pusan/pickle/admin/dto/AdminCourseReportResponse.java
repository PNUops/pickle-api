package kr.ac.pusan.pickle.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** One course workspace: totals, a daily trend and one line per student. */
public record AdminCourseReportResponse(
        Instant generatedAt,
        String timezone,
        LocalDate from,
        LocalDate to,
        int days,
        @Schema(description = "모든 키의 금액을 볼 수 있을 때만 true. false면 금액 필드는 모두 null이에요.")
        boolean financeVisible,
        UUID workspaceId,
        String name,
        List<String> ownerNames,
        CourseReportTotals totals,
        List<CourseReportDay> daily,
        @Schema(description = "기간 사용량이 많은 순. 소유자가 없는 키와 VM은 userId가 null인 한 줄로 모여요.")
        List<CourseReportStudent> students) {

    /** The whole course over the window, plus current limits. */
    public record CourseReportTotals(
            long students,
            long activeStudents,
            long requests,
            long inputTokens,
            long outputTokens,
            @Nullable BigDecimal costUsd,
            @Schema(description = "사용 중인 키의 유료 모델 한도(USD) 합계")
            @Nullable BigDecimal creditLimit,
            @Schema(description = "사용 중인 키의 유료 모델 누적 사용(USD) 합계")
            @Nullable BigDecimal creditUsage,
            long vmCount,
            long runningVmCount,
            long vcpu,
            long memoryMb) {
    }

    /** One KST day. Days without use are included with zeros. */
    public record CourseReportDay(
            LocalDate day,
            long requests,
            long inputTokens,
            long outputTokens,
            @Nullable BigDecimal costUsd) {
    }

    /** One student (the owner of the keys and VMs). */
    public record CourseReportStudent(
            @Schema(description = "소유자가 없는 키와 VM을 모은 줄이면 null")
            @Nullable UUID userId,
            @Nullable String name,
            int keyCount,
            int activeKeyCount,
            long requests,
            long inputTokens,
            long outputTokens,
            @Nullable BigDecimal costUsd,
            @Schema(description = "사용 중인 키 중 가장 낮은 일일 토큰 한도. 한도가 없으면 null")
            @Nullable Long dailyTokens,
            @Schema(description = "사용 중인 키 하나라도 오늘 토큰 한도에 닿았으면 true")
            boolean quotaExhausted,
            @Nullable BigDecimal creditLimit,
            @Nullable BigDecimal creditUsage,
            @Nullable LocalDate lastUsedDay,
            int vmCount,
            int runningVmCount,
            long vcpu,
            long memoryMb,
            long diskGb) {
    }
}
