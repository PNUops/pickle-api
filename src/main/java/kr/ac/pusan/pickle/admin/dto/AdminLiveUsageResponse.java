package kr.ac.pusan.pickle.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

@Schema(description = "관리자 실시간 현황. 최근 LLM 요청과 지금 켜져 있는 VM의 사용률이에요. "
        + "LLM 요청은 끝난 뒤에 기록되므로 진행 중인 요청은 끝날 때 나타나요.")
public record AdminLiveUsageResponse(
        @Schema(description = "응답을 만든 시각") Instant generatedAt,
        @Schema(description = "최근 LLM 요청") LiveLlm llm,
        @Schema(description = "VM 현재 상태") LiveVms vms) {

    @Schema(description = "최근 LLM 요청 요약")
    public record LiveLlm(
            @Schema(description = "최근 5분, 15분, 60분 합계") List<LiveLlmWindow> windows,
            @Schema(description = "최근 60분의 분 단위 추이. 오래된 순서이고 빈 분도 0으로 채워요.")
            List<LiveLlmMinute> minutes,
            @Schema(description = "최근 15분 동안 요청이 많은 키 소유자. 최대 10명이에요.")
            List<LiveLlmConsumer> topConsumers,
            @Schema(description = "범위 안의 마지막 요청 시각. 최근 60분에 요청이 없으면 null")
            @Nullable Instant lastRequestAt,
            @Schema(description = "게이트웨이가 30초 안에 보고한 처리 중 요청 수. 보고가 없거나 오래되면 null")
            @Nullable LiveGateway gateway) {
    }

    @Schema(description = "한 구간의 LLM 요청 합계")
    public record LiveLlmWindow(
            @Schema(description = "구간 길이(분). 5, 15, 60") int minutes,
            @Schema(description = "끝난 요청 수") long requests,
            @Schema(description = "성공한 요청 수") long succeeded,
            @Schema(description = "한도 초과로 거절된 요청 수") long rateLimited,
            @Schema(description = "그 밖의 이유로 실패한 요청 수") long failed,
            @Schema(description = "입력 토큰") long inputTokens,
            @Schema(description = "출력 토큰") long outputTokens,
            @Schema(description = "요청을 보낸 키 수") long activeKeys,
            @Schema(description = "성공한 요청의 평균 응답 시간(ms). 성공한 요청이 없으면 null")
            @Nullable Long avgLatencyMs) {
    }

    @Schema(description = "1분 동안의 LLM 요청")
    public record LiveLlmMinute(
            @Schema(description = "분의 시작 시각") Instant minute,
            @Schema(description = "끝난 요청 수") long requests,
            @Schema(description = "한도 초과와 실패를 합친 요청 수") long problems,
            @Schema(description = "입력과 출력 토큰 합") long tokens) {
    }

    @Schema(description = "최근 15분 동안 요청을 보낸 키 소유자 한 명과 그 워크스페이스")
    public record LiveLlmConsumer(
            @Schema(description = "소유자 사용자 ID. 소유자가 없으면 null") @Nullable UUID userId,
            @Schema(description = "소유자 이름. 소유자가 없으면 null") @Nullable String name,
            @Schema(description = "키가 속한 워크스페이스 ID") UUID workspaceId,
            @Schema(description = "키가 속한 워크스페이스 이름") String workspaceName,
            @Schema(description = "끝난 요청 수") long requests,
            @Schema(description = "입력과 출력 토큰 합") long tokens,
            @Schema(description = "한도 초과로 거절된 요청 수") long rateLimited,
            @Schema(description = "그 밖의 이유로 실패한 요청 수") long failed,
            @Schema(description = "마지막 요청 시각") Instant lastRequestAt) {
    }

    @Schema(description = "게이트웨이가 보고한 동시 처리 상태. 모든 기관의 요청을 합친 값이에요.")
    public record LiveGateway(
            @Schema(description = "지금 처리 중인 요청 수") int inFlight,
            @Schema(description = "게이트웨이 동시 처리 상한. 보고가 없으면 null") @Nullable Integer maxInFlight,
            @Schema(description = "게이트웨이가 마지막으로 보고한 시각") Instant reportedAt) {
    }

    @Schema(description = "VM 현재 상태")
    public record LiveVms(
            @Schema(description = "범위 안의 VM 수. 삭제된 VM은 빼요.") int total,
            @Schema(description = "켜져 있는 VM 수") int running,
            @Schema(description = "켜져 있는 VM의 vCPU 합") long runningVcpu,
            @Schema(description = "켜져 있는 VM의 메모리 합(MB)") long runningMemoryMb,
            @Schema(description = "실행 중으로 기록된 VM 가운데 하이퍼바이저 응답에서도 실행 중으로 확인한 VM 수예요. 개별 측정 항목은 비어 있을 수 있어요.")
            int measured,
            @Schema(description = "바쁜 VM 수. 최근 1시간 평균 CPU가 80% 이상이에요. 1시간 기록이 30분보다 짧으면 현재 값으로 판단해요.")
            int busy,
            @Schema(description = "노는 VM 수. 최근 7일 동안 24시간 넘게 켜져 있었고 그동안 평균 CPU가 2% 미만이에요.")
            int idle,
            @Schema(description = "실행 중으로 기록된 VM이 하이퍼바이저 응답에서도 모두 실행 중으로 확인됐으면 true예요.")
            boolean complete,
            @Schema(description = "켜져 있는 VM 전체. CPU 사용률이 높은 순서이고 사용률을 읽지 못한 VM은 뒤에 와요.")
            List<LiveVm> top) {
    }

    @Schema(description = "켜져 있는 VM 하나의 현재 사용률")
    public record LiveVm(
            @Schema(description = "VM ID") UUID vmId,
            @Schema(description = "VM 이름") String name,
            @Schema(description = "소유자 이름. 소유자가 없으면 null") @Nullable String ownerName,
            @Schema(description = "워크스페이스 이름") String workspaceName,
            @Schema(description = "할당 vCPU") int vcpu,
            @Schema(description = "할당 메모리(MB)") int memoryMb,
            @Schema(description = "CPU 사용률(%). 할당 vCPU 대비이고 읽지 못하면 null") @Nullable Double cpuPercent,
            @Schema(description = "메모리 사용률(%). 읽지 못하면 null") @Nullable Double memoryPercent,
            @Schema(description = "켜진 뒤 지난 시간(초). 읽지 못하면 null") @Nullable Long uptimeSeconds,
            @Schema(description = "최근 1시간 평균 CPU(%). 저장한 5분 표본으로 계산하고 표본이 없으면 null")
            @Nullable Double cpuAvg1h,
            @Schema(description = "최근 7일 평균 CPU(%). 켜져 있던 동안의 표본으로 계산하고 표본이 없으면 null")
            @Nullable Double cpuAvg7d,
            @Schema(description = "최근 7일 동안 표본이 있는 시간(시간). 켜져 있던 시간과 거의 같아요.") double observedHours7d,
            @Schema(description = "바쁜 VM인지") boolean busy,
            @Schema(description = "노는 VM인지") boolean idle) {
    }
}
