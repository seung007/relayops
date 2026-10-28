package com.relayops.crm.session;

import com.relayops.crm.state.CrmProfile;
import com.relayops.security.OpenedRoute;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 고정 업무 보기 3개의 세션 주소(설계서 부록 B-3). 상담 목록과 같은 역할이 읽고, 범위는 뷰를 실행할 때마다 다시 적용한다:
 * 상담 담당자는 자기 담당 상담(개인), 대표·운영 관리자·CS 팀장은 회사 전체(팀). 업무 금액은 이 역할들만 보는 칸이라 그대로 싣는다.
 */
@RestController
@Profile(CrmProfile.WITH_F0)
@RequestMapping("/api/console/crm")
class SessionWorkViewController {
    @Configuration
    @Profile(CrmProfile.WITH_F0)
    static class Routes {
        @Bean
        OpenedRoute sessionWorkViewRoute() {
            return new OpenedRoute("GET", Pattern.compile("/api/console/crm/work-views/(REFUND|APPROVAL|CAUTION)"), "WORK_VIEW_READ",
                    SessionConversationController.READ);
        }
    }

    private final SessionGate gate;
    private final WorkViewService views;

    SessionWorkViewController(SessionGate gate, WorkViewService views) {
        this.gate = gate;
        this.views = views;
    }

    @GetMapping("/work-views/{view}")
    ResponseEntity<?> page(@PathVariable("view") String view, @RequestParam(name = "size", required = false) String size,
                           @RequestParam(name = "cursor", required = false) String cursor, HttpServletRequest request) {
        SessionGate.Staff staff = gate.require(request, SessionConversationController.READ);
        if (staff.denied() != null) return staff.denied();
        WorkViewService.View kind;
        try {
            kind = WorkViewService.View.valueOf(view);
        } catch (IllegalArgumentException e) {
            return SessionGate.error(request, HttpStatus.NOT_FOUND, "WORK_VIEW_NOT_FOUND", "없는 업무 보기입니다.");
        }
        int pageSize;
        try {
            pageSize = size == null ? WorkViewService.DEFAULT_SIZE : Integer.parseInt(size);
        } catch (NumberFormatException e) {
            pageSize = -1;
        }
        if (pageSize < 1 || pageSize > WorkViewService.MAX_SIZE) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "size는 1~" + WorkViewService.MAX_SIZE + " 사이 숫자여야 합니다.");
        }
        WorkViewService.Page page;
        try {
            page = views.page(kind, staff.organizationId(), staff.userId(), staff.is("AGENT") ? staff.userId() : null, cursor, pageSize);
        } catch (IllegalArgumentException e) {
            return SessionGate.error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "cursor 값이 맞지 않습니다. 첫 쪽부터 다시 불러 주세요.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("view", kind.name());
        body.put("scope", staff.is("AGENT") ? "PERSONAL" : "TEAM");
        body.put("items", page.items());
        Map<String, Object> paging = new LinkedHashMap<>();
        paging.put("size", pageSize);
        paging.put("hasNext", page.nextCursor() != null);
        paging.put("nextCursor", page.nextCursor());
        body.put("page", paging);
        return ResponseEntity.ok(body);
    }
}
