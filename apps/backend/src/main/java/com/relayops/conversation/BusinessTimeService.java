package com.relayops.conversation;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;

@Service
public class BusinessTimeService {
    private final JdbcClient jdbc;

    public BusinessTimeService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Instant firstHumanResponseDueAt(long organizationId, Instant from) {
        Settings settings = settings(organizationId);
        ZonedDateTime cursor = from.atZone(settings.zoneId());
        long remaining = settings.targetMinutes();

        while (true) {
            LocalDate date = cursor.toLocalDate();
            if (!isBusinessDay(organizationId, date)) {
                cursor = date.plusDays(1).atTime(settings.start()).atZone(settings.zoneId());
                continue;
            }

            ZonedDateTime start = date.atTime(settings.start()).atZone(settings.zoneId());
            ZonedDateTime end = date.atTime(settings.end()).atZone(settings.zoneId());
            if (cursor.isBefore(start)) {
                cursor = start;
            }
            if (!cursor.isBefore(end)) {
                cursor = date.plusDays(1).atTime(settings.start()).atZone(settings.zoneId());
                continue;
            }

            long available = ChronoUnit.MINUTES.between(cursor, end);
            if (remaining <= available) {
                return cursor.plusMinutes(remaining).toInstant();
            }
            remaining -= available;
            cursor = date.plusDays(1).atTime(settings.start()).atZone(settings.zoneId());
        }
    }

    /** 조직 시간대 기준 오늘 날짜 */
    public LocalDate today(long organizationId) {
        return LocalDate.now(settings(organizationId).zoneId());
    }

    /** 조직 시간대 기준으로 시각을 날짜로 바꾼다 */
    public LocalDate localDate(long organizationId, Instant instant) {
        return instant.atZone(settings(organizationId).zoneId()).toLocalDate();
    }

    /**
     * 기준일 다음 영업일부터 세어 {@code days}번째 영업일을 돌려준다. 조직 영업일 달력(공휴일)을 따른다.
     * 예: 환급 기한(L-15)은 반품을 반환받은 날부터 3영업일.
     */
    public LocalDate addBusinessDays(long organizationId, LocalDate start, int days) {
        LocalDate cursor = start;
        int counted = 0;
        while (counted < days) {
            cursor = cursor.plusDays(1);
            if (isBusinessDay(organizationId, cursor)) counted++;
        }
        return cursor;
    }

    private Settings settings(long organizationId) {
        return jdbc.sql("""
                        SELECT organization_timezone, business_start, business_end,
                               first_human_response_target_minutes
                        FROM organization_settings WHERE organization_id = :organizationId
                        """)
                .param("organizationId", organizationId)
                .query((rs, rowNum) -> new Settings(
                        ZoneId.of(rs.getString("organization_timezone")),
                        rs.getObject("business_start", LocalTime.class),
                        rs.getObject("business_end", LocalTime.class),
                        rs.getInt("first_human_response_target_minutes")
                ))
                .optional()
                // 회사 설정 행이 아직 없는 회사(예: 직원 로그인 검증 회사)는 표의 기본값(V4)과 같은 값으로 계산한다
                .orElseGet(() -> new Settings(ZoneId.of("Asia/Seoul"), LocalTime.of(9, 0), LocalTime.of(18, 0), 60));
    }

    private boolean isBusinessDay(long organizationId, LocalDate date) {
        Boolean override = jdbc.sql("""
                        SELECT is_open FROM organization_business_calendar
                        WHERE organization_id = :organizationId AND business_date = :businessDate
                        """)
                .param("organizationId", organizationId)
                .param("businessDate", Date.valueOf(date))
                .query(Boolean.class)
                .optional()
                .orElse(null);
        if (override != null) {
            return override;
        }
        return date.getDayOfWeek() != DayOfWeek.SATURDAY && date.getDayOfWeek() != DayOfWeek.SUNDAY;
    }

    private record Settings(ZoneId zoneId, LocalTime start, LocalTime end, int targetMinutes) {
    }
}
