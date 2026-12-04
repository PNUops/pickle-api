package kr.ac.pusan.pickle.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

@Schema(description = "한 사람이 한 워크스페이스에서 최근 60분 동안 보낸 LLM 요청. 최근 것부터 최대 30건이에요.")
public record AdminLiveRequestsResponse(
        @Schema(description = "응답을 만든 시각") Instant generatedAt,
        @Schema(description = "끝난 요청. 최근 것부터") List<LiveRequest> requests) {

    @Schema(description = "끝난 LLM 요청 한 건")
    public record LiveRequest(
            @Schema(description = "요청 시각") Instant requestedAt,
            @Schema(description = "요청에 쓴 키 이름") String keyName,
            @Schema(description = "요청한 공개 모델 이름. 모르면 null") @Nullable String model,
            @Schema(description = "결과. OK, RATE_LIMITED, 그 밖의 값은 실패") String status,
            @Schema(description = "실패 종류. 성공이면 null") @Nullable String errorType,
            @Schema(description = "입력 토큰") long inputTokens,
            @Schema(description = "출력 토큰") long outputTokens,
            @Schema(description = "응답 시간(ms)") long latencyMs) {
    }
}
