package com.relayops.ddaiga;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relayops.api.Actor;
import com.relayops.audit.AuditOutboxRepository;
import com.relayops.conversation.BusinessTimeService;
import com.relayops.conversation.Conversation;
import com.relayops.conversation.ConversationRepository;
import com.relayops.conversation.ConversationStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 사이트 문의 가져오기(설계서 2부 10장). 커서 뒤 항목을 오래된 순으로 받아 `inquiry`는 새 사람 전용 상담, `message`는 그 문의 상담의 방문자 글로 넣는다.
 * 한 묶음은 한 트랜잭션이고 커서는 그 트랜잭션의 끝에서 옮긴다. 항목 `ref`는 유일해서 두 번 받아도 한 건이다.
 * 이 고객사 상담에는 AI 분석을 요청하지 않고 시스템 글을 만들지 않는다. 글 원문은 상담 메시지에만 저장하고 로그에 남기지 않는다.
 */
@Component
public class DdaigaInbound {
    private static final Logger log = LoggerFactory.getLogger(DdaigaInbound.class);
    static final int SUBJECT_MAX = 160;
    static final String DEFAULT_SUBJECT = "뛰다가 아메리카노 문의";

    public record Item(UUID ref, String kind, UUID inquiryRef, String subject, String body, Instant createdAt) {}

    public record Page(List<Item> items, String nextCursor) {}

    public record Result(String code, int pages, int stored, int duplicates, int orphans) {}

    static final class InvalidResponse extends Exception {
        InvalidResponse(String message) {
            super(message);
        }
    }

    private record Counts(int stored, int duplicates, int orphans) {}

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final DdaigaSiteClient site;
    private final DdaigaSyncLog syncLog;
    private final HumanOnlyTenants tenants;
    private final ConversationRepository conversations;
    private final BusinessTimeService businessTime;
    private final AuditOutboxRepository events;
    private final int pageLimit;
    private final int maxPages;

    public DdaigaInbound(JdbcTemplate db, TransactionTemplate transaction, ObjectMapper json, DdaigaSiteClient site, DdaigaSyncLog syncLog,
                         HumanOnlyTenants tenants, ConversationRepository conversations, BusinessTimeService businessTime,
                         AuditOutboxRepository events,
                         @Value("${relayops.ddaiga.page-limit:20}") int pageLimit,
                         @Value("${relayops.ddaiga.max-pages-per-tick:25}") int maxPages) {
        this.db = db;
        this.transaction = transaction;
        this.json = json;
        this.site = site;
        this.syncLog = syncLog;
        this.tenants = tenants;
        this.conversations = conversations;
        this.businessTime = businessTime;
        this.events = events;
        this.pageLimit = Math.max(1, Math.min(50, pageLimit));
        this.maxPages = Math.max(1, maxPages);
    }

    public Result runOnce() {
        Long org = tenants.organizationId(HumanOnlyTenants.DDAIGA).orElse(null);
        if (org == null) return new Result("NO_TENANT", 0, 0, 0, 0);
        String halted = syncLog.inboundHalted(org);
        if (halted != null) return new Result("HALTED_" + halted, 0, 0, 0, 0);
        int pages = 0;
        int stored = 0;
        int duplicates = 0;
        int orphans = 0;
        while (pages < maxPages) {
            String cursor = db.queryForObject("SELECT inbound_cursor FROM ddaiga_sync_state WHERE organization_id = ?", String.class, org);
            long started = System.nanoTime();
            DdaigaSiteClient.Reply reply;
            try {
                reply = site.fetch(cursor, pageLimit);
            } catch (IOException transport) {
                syncLog.append(org, DdaigaSyncLog.Direction.INBOUND, 0, "RETRY_TRANSPORT", null, elapsed(started));
                return new Result("RETRY_TRANSPORT", pages, stored, duplicates, orphans);
            }
            int status = reply.status();
            if (status != 200) {
                String code = stopOrRetry(org, status);
                syncLog.append(org, DdaigaSyncLog.Direction.INBOUND, 0, code, status, elapsed(started));
                return new Result(code, pages, stored, duplicates, orphans);
            }
            Page page;
            try {
                page = parse(json, reply.body(), cursor);
            } catch (InvalidResponse invalid) {
                // 약속과 다른 응답은 건너뛰지 않고 멈춘다(커서를 옮기지 않아 잃는 항목이 없음). 본문은 로그에 남기지 않는다
                syncLog.haltInbound(org, "INVALID_RESPONSE");
                syncLog.append(org, DdaigaSyncLog.Direction.INBOUND, 0, "HALT_INVALID_RESPONSE", status, elapsed(started));
                log.error("ddaiga inbound halted: response does not match the contract ({})", invalid.getMessage());
                return new Result("HALT_INVALID_RESPONSE", pages, stored, duplicates, orphans);
            }
            pages++;
            if (page.items().isEmpty()) {
                syncLog.append(org, DdaigaSyncLog.Direction.INBOUND, 0, "OK_EMPTY", status, elapsed(started));
                break;
            }
            Counts counts = transaction.execute(tx -> store(org, cursor, page));
            if (counts == null) {
                syncLog.append(org, DdaigaSyncLog.Direction.INBOUND, 0, "CURSOR_MOVED", status, elapsed(started));
                break;
            }
            stored += counts.stored();
            duplicates += counts.duplicates();
            orphans += counts.orphans();
            syncLog.append(org, DdaigaSyncLog.Direction.INBOUND, counts.stored(), counts.orphans() > 0 ? "OK_WITH_ORPHAN" : "OK", status, elapsed(started));
            if (counts.orphans() > 0) log.error("ddaiga inbound: {} message(s) with unknown inquiryRef were kept without a conversation", counts.orphans());
            if (page.items().size() < pageLimit || Objects.equals(page.nextCursor(), cursor)) break;
        }
        return new Result("OK", pages, stored, duplicates, orphans);
    }

    /** 400·404·그 밖 4xx는 가져오기만, 401은 두 방향 모두 멈춘다. 5xx·503·429는 다음 차례에 다시. */
    private String stopOrRetry(long org, int status) {
        if (status >= 500 || status == 429 || status == 408) return "RETRY_HTTP_" + status;
        if (status == 401) {
            syncLog.haltAll(org, "AUTH_401");
            log.error("ddaiga sync halted: site answered 401 (check DDAIGA_SYNC_SECRET)");
            return "HALT_HTTP_401";
        }
        syncLog.haltInbound(org, "HTTP_" + status);
        log.error("ddaiga inbound halted: site answered {}", status);
        return "HALT_HTTP_" + status;
    }

    /** 약속의 응답 모양을 검사한다. 하나라도 어긋나면 묶음 전체를 받지 않는다. */
    static Page parse(ObjectMapper json, String body, String after) throws InvalidResponse {
        JsonNode root;
        try {
            root = json.readTree(body == null ? "" : body);
        } catch (IOException e) {
            throw new InvalidResponse("not json");
        }
        if (root == null || !root.isObject() || !root.path("items").isArray()) throw new InvalidResponse("items missing");
        JsonNode next = root.get("nextCursor");
        String nextCursor = next == null || next.isNull() ? null : (next.isTextual() ? next.asText() : null);
        if (next != null && !next.isNull() && !next.isTextual()) throw new InvalidResponse("nextCursor not text");
        List<Item> items = new ArrayList<>();
        for (JsonNode node : root.path("items")) {
            if (!node.isObject()) throw new InvalidResponse("item not object");
            UUID ref = uuid(node, "ref");
            String kind = node.path("kind").asText("");
            if (!kind.equals("inquiry") && !kind.equals("message")) throw new InvalidResponse("unknown kind");
            UUID inquiryRef = uuid(node, "inquiryRef");
            JsonNode bodyNode = node.get("body");
            if (bodyNode == null || !bodyNode.isTextual() || bodyNode.asText().isBlank()) throw new InvalidResponse("body missing");
            JsonNode subjectNode = node.get("subject");
            if (subjectNode != null && !subjectNode.isNull() && !subjectNode.isTextual()) throw new InvalidResponse("subject not text");
            String subject = subjectNode == null || subjectNode.isNull() ? null : subjectNode.asText();
            Instant createdAt;
            try {
                createdAt = OffsetDateTime.parse(node.path("createdAt").asText("")).toInstant();
            } catch (DateTimeParseException e) {
                throw new InvalidResponse("createdAt not ISO");
            }
            items.add(new Item(ref, kind, inquiryRef, subject, bodyNode.asText(), createdAt));
        }
        if (!items.isEmpty() && (nextCursor == null || nextCursor.isBlank())) throw new InvalidResponse("nextCursor missing");
        return new Page(items, items.isEmpty() ? after : nextCursor);
    }

    private static UUID uuid(JsonNode node, String field) throws InvalidResponse {
        try {
            return UUID.fromString(node.path(field).asText(""));
        } catch (IllegalArgumentException e) {
            throw new InvalidResponse(field + " not uuid");
        }
    }

    /** 한 묶음 저장. 시작할 때의 커서가 그대로일 때만(다른 실행이 먼저 옮겼으면 null) 저장하고 끝에서 커서를 옮긴다. */
    private Counts store(long org, String cursor, Page page) {
        String current = db.queryForObject("SELECT inbound_cursor FROM ddaiga_sync_state WHERE organization_id = ? FOR UPDATE", String.class, org);
        if (!Objects.equals(current, cursor)) return null;
        int stored = 0;
        int duplicates = 0;
        int orphans = 0;
        for (Item item : page.items()) {
            if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM ddaiga_inbound_items WHERE ref = ?)", Boolean.class, item.ref()))) {
                duplicates++;
                continue;
            }
            Long conversation = latestConversation(org, item.inquiryRef());
            long[] placed;
            if (conversation == null && item.kind().equals("inquiry")) {
                long customer = customer(org, item.inquiryRef());
                long created = newConversation(org, customer, null, item.inquiryRef(), item.subject());
                placed = new long[]{created, visitorMessage(org, created, item.body())};
            } else if (conversation == null) {
                db.update("""
                        INSERT INTO ddaiga_inbound_items(ref, organization_id, kind, inquiry_ref, site_created_at, outcome) VALUES (?, ?, ?, ?, ?, 'ORPHAN')""",
                        item.ref(), org, item.kind(), item.inquiryRef(), Timestamp.from(item.createdAt()));
                orphans++;
                continue;
            } else {
                // 이미 아는 문의 번호면 inquiry가 다시 와도 이어 쓴 글로 넣는다(같은 문의에 상담을 둘 만들지 않음)
                placed = append(org, conversation, item);
            }
            db.update("""
                    INSERT INTO ddaiga_inbound_items(ref, organization_id, kind, inquiry_ref, site_created_at, conversation_id, message_id, outcome)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'STORED')""",
                    item.ref(), org, item.kind(), item.inquiryRef(), Timestamp.from(item.createdAt()), placed[0], placed[1]);
            stored++;
        }
        db.update("UPDATE ddaiga_sync_state SET inbound_cursor = ?, last_inbound_at = now(), updated_at = now() WHERE organization_id = ?",
                page.nextCursor(), org);
        return new Counts(stored, duplicates, orphans);
    }

    private Long latestConversation(long org, UUID inquiryRef) {
        return db.queryForList("""
                SELECT conversation_id FROM ddaiga_conversations WHERE organization_id = ? AND inquiry_ref = ? ORDER BY conversation_id DESC LIMIT 1""",
                Long.class, org, inquiryRef).stream().findFirst().orElse(null);
    }

    /** 문의마다 식별 전 고객 행 하나. 이름·연락처는 받지 않고, CRM 자동화에서 처음부터 뺀다. */
    private long customer(long org, UUID inquiryRef) {
        return db.queryForObject("""
                INSERT INTO customers(organization_id, external_key, name, automation_excluded) VALUES (?, ?, '방문자', TRUE)
                ON CONFLICT (organization_id, external_key) DO UPDATE SET automation_excluded = TRUE RETURNING id""",
                Long.class, org, "ddaiga:" + inquiryRef);
    }

    private long newConversation(long org, long customer, Long related, UUID inquiryRef, String subject) {
        Instant due = businessTime.firstHumanResponseDueAt(org, Instant.now());
        long id = db.queryForObject("""
                INSERT INTO conversations(organization_id, customer_id, related_conversation_id, subject, automation_mode, auto_reply_blocked,
                                          next_actor, next_response_due_at)
                VALUES (?, ?, ?, ?, 'HUMAN_ONLY', TRUE, 'TEAM_LEAD', ?) RETURNING id""",
                Long.class, org, customer, related, subject(subject), Timestamp.from(due));
        db.update("INSERT INTO ddaiga_conversations(conversation_id, organization_id, inquiry_ref) VALUES (?, ?, ?)", id, org, inquiryRef);
        conversations.addStatusHistory(org, id, null, ConversationStatus.IN_PROGRESS, "사이트 문의 가져옴(사람 전용)", "CUSTOMER", customer);
        events.record(org, id, "CASE_CREATED", customerActor(org, customer), "사이트 문의 가져옴(사람 전용)",
                Map.of("status", ConversationStatus.IN_PROGRESS.name(), "source", "DDAIGA_SYNC", "relatedConversationId", related == null ? 0 : related));
        return id;
    }

    private long visitorMessage(long org, long conversation, String body) {
        return conversations.addMessage(org, conversation, "CUSTOMER", null, "HUMAN", false, body.strip());
    }

    /** 이어 쓴 글. 닫힌 상담은 다시 열지 않고 관련 새 상담을 만든다. 대기·해결 확인 중이면 진행 중으로 돌려 사람이 다시 본다. */
    private long[] append(long org, long conversationId, Item item) {
        Conversation current = conversations.findForUpdate(org, conversationId);
        if (current.status() == ConversationStatus.CLOSED) {
            long created = newConversation(org, current.customerId(), conversationId, item.inquiryRef(), current.subject());
            return new long[]{created, visitorMessage(org, created, item.body())};
        }
        long message = visitorMessage(org, conversationId, item.body());
        Actor visitor = customerActor(org, current.customerId());
        if (current.status() == ConversationStatus.SNOOZED || current.status() == ConversationStatus.RESOLVED) {
            if (conversations.transition(current, ConversationStatus.IN_PROGRESS, null, null, null, true) == 1) {
                conversations.addStatusHistory(org, conversationId, current.status(), ConversationStatus.IN_PROGRESS,
                        "사이트 방문자 추가 글", "CUSTOMER", current.customerId());
                events.record(org, conversationId, "CASE_STATUS_CHANGED", visitor, "사이트 방문자 추가 글",
                        Map.of("from", current.status().name(), "to", ConversationStatus.IN_PROGRESS.name(), "autoReplyBlocked", true));
            }
        }
        conversations.updateResponsibility(org, conversationId, current.assignedUserId() == null ? "TEAM_LEAD" : "AGENT",
                businessTime.firstHumanResponseDueAt(org, Instant.now()));
        events.record(org, conversationId, "CUSTOMER_MESSAGE_RECEIVED", visitor, "사이트 방문자 추가 글", Map.of("messageId", message));
        return new long[]{conversationId, message};
    }

    static String subject(String subject) {
        if (subject == null || subject.isBlank()) return DEFAULT_SUBJECT;
        String stripped = subject.strip();
        if (stripped.codePointCount(0, stripped.length()) <= SUBJECT_MAX) return stripped;
        return stripped.substring(0, stripped.offsetByCodePoints(0, SUBJECT_MAX));
    }

    private static Actor customerActor(long org, long customer) {
        return new Actor(org, customer, Actor.ActorType.CUSTOMER, Actor.Role.CUSTOMER);
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}
