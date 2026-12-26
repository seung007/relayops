package com.relayops.ax.queue;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * CS 문의의 AI 분석 대기열(V60 cs_ai_jobs). 접수 트랜잭션 안에서 한 줄을 남기고(enqueue), 대기열 워커가 SKIP LOCKED로 꺼낸다(claim).
 * 꺼낼 때마다 실행 번호(claim_no)가 1씩 오르고, 끝내기·다시 미루기는 그 번호가 같을 때만 된다. 실행권(lease_until)이 지나 다른 워커가
 * 가져간 뒤 늦게 끝난 워커의 쓰기는 0행으로 끝난다.
 */
@Repository
public class CsAiJobs {
    public record Job(long id, long organizationId, long conversationId, int attempts, long claimNo) {}

    private static final RowMapper<Job> JOB = (rs, n) ->
            new Job(rs.getLong("id"), rs.getLong("organization_id"), rs.getLong("conversation_id"), rs.getInt("attempts"), rs.getLong("claim_no"));

    private final JdbcTemplate db;

    public CsAiJobs(JdbcTemplate db) {
        this.db = db;
    }

    /**
     * 부르는 쪽의 트랜잭션에 함께 들어간다: 상담·메시지가 저장되면 분석할 일도 같이 저장되고, 하나라도 실패하면 둘 다 없다.
     * 아직 시작하지 않은 분석이 있으면 새로 만들지 않는다(연달아 온 메시지는 분석 한 번으로 합침, 분석은 꺼낼 때의 최신 메시지 기준).
     * 이관됐거나 자동 응답이 막힌 상담, 사람 전용 상담, 사람 전용 고객사(설계서 2부 10장)의 상담, 닫힌 상담은 AI를 부르지 않는다.
     */
    public boolean enqueue(long organizationId, long conversationId) {
        return db.update("""
                INSERT INTO cs_ai_jobs(organization_id, conversation_id)
                SELECT c.organization_id, c.id FROM conversations c
                WHERE c.organization_id = ? AND c.id = ? AND c.handoff_reason IS NULL AND NOT c.auto_reply_blocked
                  AND c.automation_mode = 'AI_ALLOWED' AND c.status <> 'CLOSED'
                  AND NOT EXISTS (SELECT 1 FROM human_only_tenants h WHERE h.organization_id = c.organization_id)
                ON CONFLICT (conversation_id) WHERE status = 'READY' DO NOTHING""", organizationId, conversationId) == 1;
    }

    /** 실행 시각이 된 일을 먼저, 모자라면 실행권이 지난 일을 이어받는다. 각각 짧은 문장 하나라 잠금을 오래 쥐지 않는다. */
    public List<Job> claim(String owner, int limit, Duration lease) {
        List<Job> jobs = new ArrayList<>(db.query("""
                UPDATE cs_ai_jobs j SET status = 'RUNNING', attempts = j.attempts + 1, claim_no = j.claim_no + 1,
                       lease_owner = ?, lease_until = now() + make_interval(secs => ?)
                WHERE j.id IN (SELECT id FROM cs_ai_jobs WHERE status = 'READY' AND next_run_at <= now()
                               ORDER BY next_run_at, id LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING j.id, j.organization_id, j.conversation_id, j.attempts, j.claim_no""",
                JOB, owner, (double) lease.toSeconds(), limit));
        if (jobs.size() < limit) {
            jobs.addAll(db.query("""
                    UPDATE cs_ai_jobs j SET attempts = j.attempts + 1, claim_no = j.claim_no + 1,
                           lease_owner = ?, lease_until = now() + make_interval(secs => ?)
                    WHERE j.id IN (SELECT id FROM cs_ai_jobs WHERE status = 'RUNNING' AND lease_until < now()
                                   ORDER BY lease_until LIMIT ? FOR UPDATE SKIP LOCKED)
                    RETURNING j.id, j.organization_id, j.conversation_id, j.attempts, j.claim_no""",
                    JOB, owner, (double) lease.toSeconds(), limit - jobs.size()));
        }
        return jobs;
    }

    /** 실행 번호가 같을 때만 끝낸다. false면 실행권을 잃은 것(다른 워커가 이어받음). */
    public boolean complete(Job job) {
        return db.update("""
                UPDATE cs_ai_jobs SET status = 'DONE', finished_at = now(), lease_owner = NULL, lease_until = NULL
                WHERE id = ? AND claim_no = ? AND status = 'RUNNING'""", job.id(), job.claimNo()) == 1;
    }

    public enum Outcome { RETRY, FAILED, SUPERSEDED, LOST }

    /** 예상하지 못한 오류: 횟수가 남았으면 delay 뒤로 미루고, 다 썼으면 FAILED로 끝낸다. */
    public Outcome retryLater(Job job, Duration delay, int maxAttempts, String error) {
        String reason = error == null ? null : error.substring(0, Math.min(200, error.length()));
        if (job.attempts() >= maxAttempts) {
            int n = db.update("""
                    UPDATE cs_ai_jobs SET status = 'FAILED', finished_at = now(), lease_owner = NULL, lease_until = NULL, last_error = ?
                    WHERE id = ? AND claim_no = ? AND status = 'RUNNING'""", reason, job.id(), job.claimNo());
            return n == 1 ? Outcome.FAILED : Outcome.LOST;
        }
        try {
            int n = db.update("""
                    UPDATE cs_ai_jobs SET status = 'READY', next_run_at = now() + make_interval(secs => ?),
                           lease_owner = NULL, lease_until = NULL, last_error = ?
                    WHERE id = ? AND claim_no = ? AND status = 'RUNNING'""", delay.toMillis() / 1000.0, reason, job.id(), job.claimNo());
            return n == 1 ? Outcome.RETRY : Outcome.LOST;
        } catch (DuplicateKeyException newer) {
            // 그사이 같은 상담에 새 분석이 들어왔다. 새 분석이 최신 메시지로 다시 판단하므로 이 줄은 끝낸다
            db.update("""
                    UPDATE cs_ai_jobs SET status = 'DONE', finished_at = now(), lease_owner = NULL, lease_until = NULL, last_error = 'SUPERSEDED'
                    WHERE id = ? AND claim_no = ? AND status = 'RUNNING'""", job.id(), job.claimNo());
            return Outcome.SUPERSEDED;
        }
    }

    public long readyCount() {
        Long n = db.queryForObject("SELECT count(*) FROM cs_ai_jobs WHERE status = 'READY'", Long.class);
        return n == null ? 0 : n;
    }

    public double oldestReadySeconds() {
        Double v = db.queryForObject("SELECT EXTRACT(EPOCH FROM now() - min(created_at)) FROM cs_ai_jobs WHERE status = 'READY'", Double.class);
        return v == null ? 0 : v;
    }
}
