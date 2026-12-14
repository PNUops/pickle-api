package kr.ac.pusan.pickle.user;

import io.swagger.v3.oas.annotations.Operation;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.user.dto.CourseGuidanceResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me/course-guidance")
public class CourseGuidanceController {
    private final CourseGuidanceService guidance;

    public CourseGuidanceController(CourseGuidanceService guidance) {
        this.guidance = guidance;
    }

    @GetMapping
    @Operation(summary = "내 수업 공간과 예약 결과",
            description = "현재 참여 중인 수업 공간 전체와 본인 대상자 결과를 조회해요. 대상자 결과는 최신 등록 순이며 page는 0부터, size는 1~100이에요. 조회는 가입이나 자원 생성, 알림 확인 상태를 변경하지 않아요.")
    public CourseGuidanceResponse getMyCourseGuidance(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return guidance.get(actor, page, size);
    }
}
