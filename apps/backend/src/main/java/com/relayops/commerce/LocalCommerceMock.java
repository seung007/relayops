package com.relayops.commerce;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class LocalCommerceMock implements CommerceAdapter {
    private final JdbcTemplate db;

    public LocalCommerceMock(JdbcTemplate db) { this.db = db; }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Result result(long org, long order, long amount, String key) {
        var rows = db.queryForList("SELECT order_id, amount FROM mock_cancellation_results WHERE organization_id=? AND idempotency_key=?", org, key);
        var counts=db.queryForList("SELECT calls FROM mock_commerce_orders WHERE organization_id=? AND order_id=?",Integer.class,org,order);
        int attempts=counts.isEmpty() ? 0 : counts.get(0);
        if (rows.isEmpty()) return new Result(Outcome.NOT_FOUND, null, attempts);
        var row = rows.get(0);
        boolean matches = ((Number) row.get("order_id")).longValue() == order && ((Number) row.get("amount")).longValue() == amount;
        return matches ? new Result(Outcome.SUCCEEDED, null, attempts) : new Result(Outcome.PERMANENT_ERROR, "IDEMPOTENCY_CONFLICT", attempts);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Result cancel(long org, long order, long amount, String key) {
        var rows = db.queryForList("SELECT * FROM mock_commerce_orders WHERE organization_id=? AND order_id=? FOR UPDATE", org, order);
        if (rows.isEmpty()) return new Result(Outcome.PERMANENT_ERROR, "ORDER_NOT_FOUND");
        Result prior = result(org, order, amount, key);
        if (prior.outcome() != Outcome.NOT_FOUND) return prior;
        var row = rows.get(0);
        if (!"READY".equals(row.get("status")) || ((Number) row.get("amount")).longValue() != amount)
            return new Result(Outcome.PERMANENT_ERROR, "ORDER_CHANGED");
        int calls = ((Number) row.get("calls")).intValue() + 1;
        db.update("UPDATE mock_commerce_orders SET calls=? WHERE organization_id=? AND order_id=?", calls, org, order);
        String fault = (String) row.get("fault_mode");
        if ("RETRY_ALWAYS".equals(fault) || ("RETRY_ONCE".equals(fault) && calls == 1))
            return new Result(Outcome.RETRYABLE_ERROR, "MOCK_TIMEOUT_BEFORE_APPLY");
        if ("PERMANENT".equals(fault)) return new Result(Outcome.PERMANENT_ERROR, "MOCK_PERMANENT_FAILURE");
        db.update("INSERT INTO mock_cancellation_results(organization_id,idempotency_key,order_id,amount) VALUES(?,?,?,?)", org, key, order, amount);
        db.update("UPDATE mock_commerce_orders SET status='CANCELED' WHERE organization_id=? AND order_id=?", org, order);
        return "RESPONSE_LOST".equals(fault) ? new Result(Outcome.OUTCOME_UNKNOWN, "MOCK_RESPONSE_LOST") : new Result(Outcome.SUCCEEDED, null);
    }
}
