package com.relayops.api;

import com.relayops.metrics.KpiService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** CONTRACTS 3.1 `GET /api/console/kpis`. 조직 구성원만 조회한다. */
@RestController
public class KpiController {
    private final KpiService kpis;
    private final JdbcTemplate db;

    public KpiController(KpiService kpis, JdbcTemplate db) {
        this.kpis = kpis;
        this.db = db;
    }

    @GetMapping("/api/console/kpis")
    KpiService.Report kpis(@RequestHeader("X-Organization-Id") long organizationId,
                           @RequestHeader("X-Actor-Id") long actorId) {
        Integer member = db.queryForObject(
                "SELECT count(*) FROM organization_members WHERE organization_id=? AND user_id=?",
                Integer.class, organizationId, actorId);
        if (member == null || member == 0) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "조직 구성원 권한이 없습니다.");
        }
        return kpis.report(organizationId);
    }
}
