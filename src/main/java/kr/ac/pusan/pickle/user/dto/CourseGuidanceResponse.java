package kr.ac.pusan.pickle.user.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.UUID;
import kr.ac.pusan.pickle.access.ResourceType;
import kr.ac.pusan.pickle.common.web.PageResponse;
import kr.ac.pusan.pickle.llm.LlmApiKeyStatus;
import kr.ac.pusan.pickle.request.RequestRecipientStatus;
import kr.ac.pusan.pickle.request.RequestStatus;
import kr.ac.pusan.pickle.vm.VmStatus;
import kr.ac.pusan.pickle.workspace.WorkspaceKind;
import kr.ac.pusan.pickle.workspace.WorkspaceMemberRole;
import org.jspecify.annotations.Nullable;

@Schema(description = "현재 참여 중인 수업 공간 전체와 본인에게 지정된 신청 대상자 처리 결과예요. 새로 가입한 공간이나 읽음 여부를 뜻하지 않아요.")
public record CourseGuidanceResponse(
        List<CourseGuidanceCourse> courses,
        @Schema(description = "본인 대상자 결과의 페이지예요. 신청과 대상자 상태, 실제 자원 상태를 구분해요.")
        PageResponse<CourseGuidanceReservation> reservations) {

    @Schema(name = "CourseGuidanceCourse")
    public record CourseGuidanceCourse(UUID id, String name, WorkspaceKind kind, WorkspaceMemberRole myRole) { }

    @Schema(name = "CourseGuidanceReservation")
    public record CourseGuidanceReservation(
            UUID id,
            UUID workspaceId,
            ResourceType type,
            String displayName,
            RequestStatus requestStatus,
            @Schema(description = "대상자의 처리 상태예요. CREATED는 자원 행 등록이며 사용 준비 완료와 달라요. 승인 전 QUEUED는 승인 대기예요.")
            RequestRecipientStatus recipientStatus,
            @Schema(description = "신청과 공간의 연결이 일치하고 현재 개인 접근 권한으로 상세를 읽을 수 있을 때만 제공해요.")
            @Nullable CourseGuidanceResource resource,
            boolean resourceAccessible,
            @Schema(description = "현재 개인 권한으로 이어갈 수 있는 행동이에요. null이면 제공할 자원 동작이 없어요.")
            @Nullable Action nextAction) { }

    @Schema(name = "CourseGuidanceResource")
    public record CourseGuidanceResource(
            UUID id,
            String name,
            @Nullable VmStatus vmStatus,
            @Schema(description = "현재 키 상태예요. ACTIVE는 키 발급 상태이며 모든 모델의 실제 사용 성공을 보장하지 않아요.")
            @Nullable LlmApiKeyStatus llmStatus,
            @Schema(description = "개인 키 상세의 유료 연결 여부와 같은 상태예요. 금액과 사업계정 정보는 제공하지 않아요.")
            @Nullable PaidProvisioningState paidProvisioningState) { }

    @Schema(name = "CourseGuidanceAction")
    public enum Action { ISSUE_KEY, OPEN_RESOURCE }

    @Schema(name = "CourseGuidancePaidProvisioningState")
    public enum PaidProvisioningState { CONNECTED, NOT_CONNECTED }
}
