package com.relayops.crm.flow;

import com.relayops.crm.jobs.DailyCustomerRuns;
import com.relayops.crm.state.CrmProfile;
import com.relayops.crm.state.CustomerStateDailyRun;
import com.relayops.crm.jobs.BusinessClock;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 소모품 재구매 흐름 하루 실행의 정의(부록 B-8 "흐름 평가 하루 실행 첫 구현"). 후보는 흐름이 켜져 있을 때 400일 안에 상품 품목 주문이 있는 고객과,
 * 흐름이 꺼져 있어도 진행 중·보류 진입이 있는 고객. 한 고객 평가는 `flow-evaluations`와 같다.
 */
@Component
@Profile(CrmProfile.WITH_F0)
class FlowEvaluationRuns implements DailyCustomerRuns.Job {
    private final JdbcTemplate db;
    private final ConsumableFlowService flows;
    private final CustomerStateDailyRun stateRun;
    private final AbExperiments experiments;
    private final CycleProposals cycleProposals;
    private final FlowOutcomes outcomes;
    private final BusinessClock clock;

    FlowEvaluationRuns(JdbcTemplate db, ConsumableFlowService flows, CustomerStateDailyRun stateRun, AbExperiments experiments,
                       CycleProposals cycleProposals, FlowOutcomes outcomes, BusinessClock clock) {
        this.db = db;
        this.clock = clock;
        this.outcomes = outcomes;
        this.cycleProposals = cycleProposals;
        this.experiments = experiments;
        this.flows = flows;
        this.stateRun = stateRun;
    }

    /** 흐름 진입은 오늘 정기 상태 실행이 SUCCEEDED인 뒤에만(설계서 2부 6장, 부록 B-8 "회사 전체 상태 정기 발행 첫 구현"). */
    @Override
    public String precondition(long organizationId, LocalDate basis) {
        return stateRun.succeeded(organizationId, basis) ? null : "STATE_RUN_NOT_READY";
    }

    @Override
    public String key() {
        return "crm.flow-evaluation." + ConsumableFlowService.FLOW;
    }

    @Override
    public List<Long> candidates(long organizationId, LocalDate basis, long after, int limit) {
        Timestamp from = Timestamp.valueOf(basis.minusDays(400).atStartOfDay());
        return db.queryForList("""
                SELECT c.id FROM customers c WHERE c.organization_id = ? AND c.id > ?
                  AND ((EXISTS (SELECT 1 FROM crm_flows f WHERE f.organization_id = c.organization_id AND f.flow_key = ? AND f.enabled)
                        -- 품목은 회사 조건까지 이어야 V51 색인(order_items(organization_id, order_id, id))을 쓴다(없으면 고객 100명마다 품목 전체를 훑음, R2 실측 13.9초 → 1ms)
                        AND EXISTS (SELECT 1 FROM orders o JOIN order_items oi ON oi.order_id = o.id AND oi.organization_id = o.organization_id
                                    WHERE o.organization_id = c.organization_id AND o.customer_id = c.id AND oi.product_id IS NOT NULL AND o.ordered_at >= ?))
                    OR EXISTS (SELECT 1 FROM crm_flow_enrollments e WHERE e.organization_id = c.organization_id AND e.customer_id = c.id
                               AND e.status IN ('ACTIVE', 'PAUSED')))
                ORDER BY c.id LIMIT ?""", Long.class, organizationId, after, ConsumableFlowService.FLOW, from, limit);
    }

    @Override
    public void evaluate(long organizationId, long customerId, long actorUserId) {
        flows.evaluate(organizationId, customerId, clock.now());
    }

    /**
     * 하루 실행 안의 선정은 실행 행이 처음 만들어질 때 고정한 기준 시각·사건 번호 경계와 전달받은 기준일을 쓴다(재개·자정 넘김에도 같음,
     * 부록 B-8 "흐름 진입 선정 근거 기록"의 입력 고정, "주문 원천 사건과 재구매 선정 입력 경계"). 사건 번호가 없는 V44 이전 실행 행은
     * 주문 ID 상한으로 이어 간다. 진행 중 진입의 중단·발송은 실제 지금 시각으로 판단한다.
     */
    @Override
    public void evaluateInRun(long organizationId, long customerId, long actorUserId, long jobRunId, LocalDate basis) {
        ConsumableFlowService.Selection selection = db.queryForObject("""
                SELECT as_of_at, input_watermark, input_event_seq FROM job_runs WHERE organization_id = ? AND id = ?""",
                (rs, n) -> new ConsumableFlowService.Selection("JOB_RUN", jobRunId, basis, rs.getTimestamp("as_of_at").toInstant(),
                        rs.getLong("input_watermark"), (Long) rs.getObject("input_event_seq", Long.class)), organizationId, jobRunId);
        flows.evaluate(organizationId, customerId, clock.now(), selection);
    }

    /**
     * 하루 흐름 실행이 끝날 때 한 번: 닫힌 진입의 결과 판정 판(부록 B-10, 사실이 바뀌면 새 판), 문구 A/B 판정, 상품 주기 조정 제안 계산
     * (설계서 2부 5장, 제안만이고 반영은 마케팅 담당자 승인 뒤).
     * 실패하면 실행이 FAILED로 남아 재개 때 다시 한다.
     */
    @Override
    public void publish(long organizationId, long jobRunId, LocalDate basis) {
        Instant now = clock.now();
        outcomes.judgeClosed(organizationId, now);
        experiments.decideRunning(organizationId, jobRunId, now);
        cycleProposals.computeAll(organizationId, now);
    }
}
