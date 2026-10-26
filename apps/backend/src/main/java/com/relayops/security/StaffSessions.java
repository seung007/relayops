package com.relayops.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

/**
 * 서버 세션에 든 직원·회사를 요청마다 원장과 다시 맞춘다(설계서 부록 B-4).
 * 세션에는 직원 번호·로그인 시각·고른 회사 번호만 둔다. 역할은 세션에 넣지 않고 매번 지금 소속 행에서 읽는다.
 * 절대 만료(로그인 뒤 8시간), 직원 사용 중지, 로그인 정보 변경(로그인 뒤 비밀번호 교체)이면 세션을 폐기한다.
 * 유휴 만료(30분)는 Spring Session이 처리한다.
 */
@Component
@Profile(F0Profile.NAME)
public class StaffSessions {
    static final String USER_ID = "relayops.staff.userId";
    static final String AUTHENTICATED_AT = "relayops.staff.authenticatedAt";
    static final String ORGANIZATION_ID = "relayops.staff.organizationId";

    private final StaffDirectory directory;
    private final Duration absoluteTimeout;
    private final Clock clock;

    public StaffSessions(StaffDirectory directory, @Value("${relayops.auth.absolute-timeout:PT8H}") Duration absoluteTimeout) {
        this.directory = directory;
        this.absoluteTimeout = absoluteTimeout;
        this.clock = Clock.systemUTC();
    }

    public record Current(StaffDirectory.Staff staff, Optional<StaffDirectory.Membership> membership) {}

    public Optional<Current> resolve(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) return Optional.empty();
        Object userId = session.getAttribute(USER_ID);
        Object authenticatedAt = session.getAttribute(AUTHENTICATED_AT);
        if (!(userId instanceof Long id) || !(authenticatedAt instanceof Long loginMillis)) return Optional.empty();

        long now = clock.millis();
        if (now - loginMillis > absoluteTimeout.toMillis()) {
            session.invalidate();
            return Optional.empty();
        }
        Optional<StaffDirectory.Staff> staff = directory.byId(id);
        if (staff.isEmpty() || !staff.get().enabled() || staff.get().email() == null
                || (staff.get().credentialsChangedAt() != null && staff.get().credentialsChangedAt().toEpochMilli() > loginMillis)) {
            session.invalidate();
            return Optional.empty();
        }
        Optional<StaffDirectory.Membership> membership = Optional.empty();
        if (session.getAttribute(ORGANIZATION_ID) instanceof Long organizationId) {
            membership = directory.activeMembership(id, organizationId);
            if (membership.isEmpty()) session.removeAttribute(ORGANIZATION_ID);
        }
        return Optional.of(new Current(staff.get(), membership));
    }

    /** 로그인 성공: 세션 ID를 바꾸고(고정 공격 방지) 직원·로그인 시각을 적는다. 이전 회사 선택은 지운다. */
    public HttpSession signIn(HttpServletRequest request, long userId) {
        HttpSession existing = request.getSession(false);
        if (existing != null) request.changeSessionId();
        HttpSession session = request.getSession(true);
        session.removeAttribute(ORGANIZATION_ID);
        session.setAttribute(USER_ID, userId);
        session.setAttribute(AUTHENTICATED_AT, clock.millis());
        session.setAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME, Long.toString(userId));
        return session;
    }

    /** 회사 선택·전환: 권한 맥락이 바뀌므로 세션 ID도 바꾼다. */
    public void selectOrganization(HttpServletRequest request, long organizationId) {
        request.changeSessionId();
        request.getSession(false).setAttribute(ORGANIZATION_ID, organizationId);
    }

    public void signOut(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) session.invalidate();
    }
}
