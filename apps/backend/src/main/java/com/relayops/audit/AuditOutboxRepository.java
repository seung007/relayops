package com.relayops.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.api.Actor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Map;
import java.util.UUID;

@Repository
public class AuditOutboxRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper objectMapper;

    public AuditOutboxRepository(JdbcClient jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public void record(long organizationId, long aggregateId, String eventType, Actor actor,
                       String reason, Map<String, ?> payload) {
        record(organizationId, aggregateId, eventType, eventType, actor, reason, payload);
    }

    public void record(long organizationId, long aggregateId, String auditEventType, String outboxEventType,
                       Actor actor, String reason, Map<String, ?> payload) {
        String json = toJson(payload);
        jdbc.sql("""
                        INSERT INTO audit_events(
                            organization_id, aggregate_type, aggregate_id, event_type,
                            actor_type, actor_id, reason, payload
                        ) VALUES (
                            :organizationId, 'CONVERSATION', :aggregateId, :eventType,
                            :actorType, :actorId, :reason, CAST(:payload AS jsonb)
                        )
                        """)
                .param("organizationId", organizationId)
                .param("aggregateId", aggregateId)
                .param("eventType", auditEventType)
                .param("actorType", actor.type().name())
                .param("actorId", actor.actorId())
                .param("reason", reason)
                .param("payload", json)
                .update();

        jdbc.sql("""
                        INSERT INTO outbox_events(
                            id, organization_id, aggregate_type, aggregate_id, event_type, payload
                        ) VALUES (
                            :id, :organizationId, 'CONVERSATION', :aggregateId, :eventType, CAST(:payload AS jsonb)
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("organizationId", organizationId)
                .param("aggregateId", aggregateId)
                .param("eventType", outboxEventType)
                .param("payload", json)
                .update();
    }

    private String toJson(Map<String, ?> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("감사 이벤트를 JSON으로 변환할 수 없습니다.", exception);
        }
    }
}
