package kr.ac.pusan.pickle.vm.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import kr.ac.pusan.pickle.access.ResourceRole;
import kr.ac.pusan.pickle.gpu.dto.GpuVmSummary;
import kr.ac.pusan.pickle.publishing.dto.PublicationView;
import kr.ac.pusan.pickle.vm.Vm;
import kr.ac.pusan.pickle.vm.VmStatus;
import org.jspecify.annotations.Nullable;

/**
 * Contract schema {@code VmDetail} (= VmSummary + org/image/access fields
 * plus the lifecycle surface, the publish surface, and the SSH
 * surface: the requester's workspace role, whether the stored password is available
 * and revealable by the requester, and the SSH gateway host for connect hints).
 * {@code publications} lists every serving domain in id order — empty when the
 * VM is unpublished.
 */
public record VmDetailResponse(
        UUID id,
        String name,
        @Nullable String hostname,
        VmStatus status,
        @Nullable Integer vcpu,
        @Nullable Integer memoryMb,
        @Nullable Integer diskGb,
        @Schema(description = "소유 워크스페이스이며, 해당 행이 사라졌거나 조회 업무 없이 명령 결과만 확인하면 null이에요.")
        @Nullable UUID workspaceId,
        @Nullable String workspaceName,
        @Nullable String orgName,
        @Nullable String displayName,
        @Schema(description = "이 VM을 만든 신청이며, 해당 행이 사라졌거나 조회 업무 없이 명령 결과만 확인하면 null이에요.")
        @Nullable UUID requestId,
        @Nullable String statusDetail,
        @Nullable Boolean sshGatewayBlocked,
        @Nullable Instant createdAt,
        @Schema(description = "소속 기관이며, 해당 행이 사라졌거나 조회 업무 없이 명령 결과만 확인하면 null이에요.")
        @Nullable UUID orgId,
        @Schema(description = "생성에 쓴 OS 이미지이며, 해당 행이 사라졌거나 조회 업무 없이 명령 결과만 확인하면 null이에요.")
        @Nullable UUID imageId,
        @Nullable String ipAddress,
        @Nullable String sshUsername,
        @Nullable String sshHost,
        @Nullable ResourceRole myResourceRole,
        @Nullable LocalDate startDate,
        @Nullable LocalDate endDate,
        @Nullable Instant expiryStoppedAt,
        @Nullable ProvisioningTaskResponse provisioning,
        @Nullable VmDeletionResponse deletion,
        @Nullable List<PublicationView> publications,
        @Nullable Boolean passwordAvailable,
        boolean passwordRevealAllowed,
        @Schema(description = "SSH와 웹 터미널로 이 VM에 접속할 수 있는지")
        boolean accessAllowed,
        @Schema(description = "전원을 제어할 수 있는지")
        boolean powerControlAllowed,
        @Schema(description = "VM 설정을 조회하고 바꿀 수 있는지")
        boolean settingsEditAllowed,
        @Schema(description = "접근 권한 목록을 관리할 수 있는지")
        boolean accessManageAllowed,
        @Schema(description = "삭제를 접수할 수 있는지")
        boolean deleteAllowed,
        @Nullable GpuVmSummary gpu,
        Instant updatedAt,
        boolean metadataVisible,
        java.util.Set<String> allowedWorkIds,
        @Schema(description = "VM에 기록된 배치 노드의 공개 ID예요. 관리자 VM 상세의 시스템 조회 역할에만 제공하며, 삭제된 VM이나 노드가 없으면 null이에요.")
        @Nullable UUID nodeId,
        @Schema(description = "nodeId에 해당하는 노드 이름이에요. 실시간 실행 위치나 연결 상태를 확인한 값은 아니에요.")
        @Nullable String nodeName) {

    public VmDetailResponse withInstitutionWorks(java.util.Set<String> work) {
        return new VmDetailResponse(id, name, hostname, status, vcpu, memoryMb, diskGb, workspaceId, workspaceName, orgName, displayName, requestId, statusDetail, sshGatewayBlocked, createdAt, orgId, imageId, ipAddress, sshUsername, sshHost, myResourceRole, startDate, endDate, expiryStoppedAt, provisioning, deletion, publications, passwordAvailable, passwordRevealAllowed, accessAllowed, powerControlAllowed, settingsEditAllowed, accessManageAllowed, deleteAllowed, gpu, updatedAt, metadataVisible, java.util.Set.copyOf(work), nodeId, nodeName);
    }

    public VmDetailResponse withResourceProjections(@Nullable List<PublicationView> publicationProjection,
            @Nullable GpuVmSummary gpuProjection) {
        return new VmDetailResponse(id, name, hostname, status, vcpu, memoryMb, diskGb, workspaceId, workspaceName, orgName, displayName, requestId, statusDetail, sshGatewayBlocked, createdAt, orgId, imageId, ipAddress, sshUsername, sshHost, myResourceRole, startDate, endDate, expiryStoppedAt, provisioning, deletion, publicationProjection, passwordAvailable, passwordRevealAllowed, accessAllowed, powerControlAllowed, settingsEditAllowed, accessManageAllowed, deleteAllowed, gpuProjection, updatedAt, metadataVisible, allowedWorkIds, nodeId, nodeName);
    }

    public VmDetailResponse withAssignedNode(UUID assignedNodeId, String assignedNodeName) {
        return new VmDetailResponse(id, name, hostname, status, vcpu, memoryMb, diskGb, workspaceId, workspaceName,
                orgName, displayName, requestId, statusDetail, sshGatewayBlocked, createdAt, orgId, imageId,
                ipAddress, sshUsername, sshHost, myResourceRole, startDate, endDate, expiryStoppedAt, provisioning,
                deletion, publications, passwordAvailable, passwordRevealAllowed, accessAllowed, powerControlAllowed,
                settingsEditAllowed, accessManageAllowed, deleteAllowed, gpu, updatedAt, metadataVisible,
                allowedWorkIds, assignedNodeId, assignedNodeName);
    }

    /** A command reference carries only the target and its own editable current state. */
    public static VmDetailResponse commandReference(Vm vm, VmReferences refs, String workspaceName,
            String orgName, java.util.Set<String> work) {
        boolean period = work.contains("vm.period");
        boolean deletion = work.contains("vm.deletion.schedule");
        return new VmDetailResponse(vm.getPublicId(), vm.getName(), null, vm.getStatus(),
                null, null, null, refs.workspaceId(),
                workspaceName, orgName, null, null,
                null, null, null, refs.orgId(),
                null, null, null, null,
                null, period ? vm.getStartDate() : null, period ? vm.getEndDate() : null, period ? vm.getExpiryStoppedAt() : null,
                null, deletion ? VmDeletionResponse.from(vm, null) : null, null, null,
                false, false, false, false,
                false, false, null, vm.getUpdatedAt(),
                false, java.util.Set.copyOf(work), null, null);
    }

    /**
     * The five booleans are the console's gate. They exist because the answer is
     * no longer a comparison the client can make: it depends on the access list
     * and on a workspace owner's standing rights, which the client cannot see.
     * Admin surfaces pass {@code myResourceRole} null and get them all false —
     * their own authorization uses separately evaluated institution work.
     */
    public static VmDetailResponse from(Vm vm, VmReferences refs, String workspaceName,
            String orgName, String displayName,
            String ipAddress, String sshHost, ResourceRole myResourceRole,
            boolean passwordRevealAllowed, boolean accessManageAllowed,
            ProvisioningTaskResponse provisioning, List<PublicationView> publications, GpuVmSummary gpu) {
        boolean atLeastMember = myResourceRole != null
                && myResourceRole.atLeast(ResourceRole.MEMBER);
        boolean atLeastEditor = myResourceRole != null
                && myResourceRole.atLeast(ResourceRole.EDITOR);
        return new VmDetailResponse(vm.getPublicId(), vm.getName(), vm.getHostname(), vm.getStatus(),
                vm.getVcpu(), vm.getMemoryMb(), vm.getDiskGb(), refs.workspaceId(), workspaceName, orgName,
                displayName, refs.requestId(), vm.getStatusDetail(), vm.isSshGatewayBlocked(),
                vm.getCreatedAt(), refs.orgId(),
                refs.imageId(), ipAddress, vm.getSshUsername(), sshHost, myResourceRole,
                vm.getStartDate(), vm.getEndDate(), vm.getExpiryStoppedAt(), provisioning,
                VmDeletionResponse.from(vm, refs.deleteRequestedById()), publications,
                vm.getPasswordEnc() != null, passwordRevealAllowed,
                atLeastMember, atLeastMember, atLeastEditor, accessManageAllowed,
                accessManageAllowed, gpu, vm.getUpdatedAt(), true, java.util.Set.of(), null, null);
    }
}
