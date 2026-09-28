package com.relayops.ax;

import com.relayops.conversation.BusinessTimeService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * MVP 1 설계서 7절 "같은 유형 안에서 안내가 갈리는 경우".
 *
 * <p>경로 표가 자동 안내를 허용한 유형이라도, 안내에 필요한 값이 주문 원장에 확인돼 있을 때만 자동으로 보낸다.
 * 이 단계는 자동화를 좁히기만 한다. 값이 없거나 사람이 판단해야 하는 상황이면 사람에게 넘긴다.
 */
@Component
public class CsGuidanceBranch {
    public static final int REFUND_BUSINESS_DAYS = 3; // 전자상거래법 제18조 ②1호, LEGAL-DEADLINES L-15

    /**
     * @param reasonCode 사람에게 넘길 사유 코드
     * @param urgent     우선 배정 여부 (환불 법정 기한 초과)
     * @param detail     내부 기록용 설명
     */
    public record Handoff(String reasonCode, boolean urgent, String detail) {}

    private final JdbcTemplate db;
    private final BusinessTimeService businessTime;

    public CsGuidanceBranch(JdbcTemplate db, BusinessTimeService businessTime) {
        this.db = db;
        this.businessTime = businessTime;
    }

    /** @return 자동 안내해도 되면 null */
    public Handoff check(long organizationId, String csType, long orderId) {
        return switch (csType == null ? "" : csType) {
            case "B1" -> shipping(organizationId, orderId);
            case "C4" -> refund(organizationId, orderId);
            default -> null;
        };
    }

    /** B1: 출고 전은 확인된 발송 예정일, 출고 후는 출고일·택배사·송장번호가 있어야 한다. 도착일은 약속하지 않는다. */
    private Handoff shipping(long organizationId, long orderId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT status, expected_ship_date, carrier, tracking_number, shipped_at
                FROM fulfillments WHERE organization_id=? AND order_id=?
                """, organizationId, orderId);
        if (rows.isEmpty()) return new Handoff("MISSING_CONTEXT", false, "출고 정보 없음");
        Map<String, Object> f = rows.get(0);
        String status = String.valueOf(f.get("status"));
        return switch (status) {
            case "READY" -> f.get("expected_ship_date") != null ? null
                    : new Handoff("MISSING_CONTEXT", false, "출고 전인데 확인된 발송 예정일 없음");
            case "SHIPPED" -> present(f.get("carrier")) && present(f.get("tracking_number")) && f.get("shipped_at") != null
                    ? null : new Handoff("MISSING_CONTEXT", false, "배송 중인데 출고일·택배사·송장번호 중 없는 값이 있음");
            case "DELIVERED" -> new Handoff("HUMAN_JUDGMENT_REQUIRED", false, "배송 완료로 기록됐는데 배송 지연 문의 (분실 가능성)");
            default -> new Handoff("HUMAN_JUDGMENT_REQUIRED", false, "출고 상태 " + status + "에서는 배송 안내를 자동으로 하지 않음");
        };
    }

    /**
     * C4: 반품 도착 전이거나 도착 후 3영업일 이내면 환불 기준을 안내한다.
     * 도착 후 3영업일이 지났는데 환불 전이면 자동 안내 없이 사람에게 우선 배정한다. 판정은 고객 표현이 아니라 반품 도착일로 한다.
     */
    private Handoff refund(long organizationId, long orderId) {
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT received_at, refunded_at FROM order_returns WHERE organization_id=? AND order_id=?
                """, organizationId, orderId);
        if (rows.isEmpty()) return new Handoff("MISSING_CONTEXT", false, "반품 접수 기록 없음 (도착일 확인 불가)");
        Map<String, Object> r = rows.get(0);
        if (r.get("received_at") == null || r.get("refunded_at") != null) return null;
        LocalDate received = businessTime.localDate(organizationId, ((Timestamp) r.get("received_at")).toInstant());
        LocalDate due = businessTime.addBusinessDays(organizationId, received, REFUND_BUSINESS_DAYS);
        if (businessTime.today(organizationId).isAfter(due)) {
            return new Handoff("HUMAN_JUDGMENT_REQUIRED", true, "환불 법정 기한 초과 (도착 " + received + ", 기한 " + due + ")");
        }
        return null;
    }

    private static boolean present(Object value) {
        return value != null && !String.valueOf(value).isBlank();
    }
}
