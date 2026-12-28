package com.relayops.ddaiga;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 연결 이력(V61 ddaiga_sync_log)과 멈춤 상태. 이력은 방향·건수·결과 코드·HTTP 상태·걸린 시간만 남기고 글 내용은 넣지 않는다.
 * 부르는 쪽 트랜잭션이 되돌려져도 시도 기록은 남도록 따로 커밋한다.
 */
@Component
public class DdaigaSyncLog {
    public enum Direction { INBOUND, REPLY, LABEL, AI_SKIP, WORKER }

    private final JdbcTemplate db;
    private final TransactionTemplate separate;

    public DdaigaSyncLog(JdbcTemplate db, PlatformTransactionManager transactions) {
        this.db = db;
        this.separate = new TransactionTemplate(transactions);
        this.separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void append(long organizationId, Direction direction, int count, String resultCode, Integer httpStatus, long elapsedMs) {
        separate.executeWithoutResult(status -> db.update("""
                INSERT INTO ddaiga_sync_log(organization_id, direction, item_count, result_code, http_status, elapsed_ms) VALUES (?, ?, ?, ?, ?, ?)""",
                organizationId, direction.name(), Math.max(0, count), resultCode, httpStatus, Math.max(0, elapsedMs)));
    }

    /** 가져오기를 멈춘다(400·404·응답 모양 틀림). 사람이 원인을 고친 뒤 푼다. */
    public void haltInbound(long organizationId, String reason) {
        separate.executeWithoutResult(status -> db.update("""
                UPDATE ddaiga_sync_state SET inbound_halted_reason = ?, halted_at = now(), updated_at = now()
                WHERE organization_id = ? AND inbound_halted_reason IS NULL""", reason, organizationId));
    }

    /** 인증이 틀리면(401) 두 방향 모두 멈춘다. */
    public void haltAll(long organizationId, String reason) {
        separate.executeWithoutResult(status -> db.update("""
                UPDATE ddaiga_sync_state SET inbound_halted_reason = coalesce(inbound_halted_reason, ?),
                       outbound_halted_reason = coalesce(outbound_halted_reason, ?), halted_at = now(), updated_at = now()
                WHERE organization_id = ?""", reason, reason, organizationId));
    }

    public String inboundHalted(long organizationId) {
        return db.queryForObject("SELECT inbound_halted_reason FROM ddaiga_sync_state WHERE organization_id = ?", String.class, organizationId);
    }

    public String outboundHalted(long organizationId) {
        return db.queryForObject("SELECT outbound_halted_reason FROM ddaiga_sync_state WHERE organization_id = ?", String.class, organizationId);
    }
}
