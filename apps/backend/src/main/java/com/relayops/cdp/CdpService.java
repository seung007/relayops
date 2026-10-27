package com.relayops.cdp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relayops.api.Actor;
import com.relayops.api.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * MVP 2~3 구현 단계 1: 원천 수집과 고객 식별 연결 (CONTRACTS 10.1·10.8.3, DOMAIN 10-4, 설계 v6 D9~D16).
 *
 * <p>한 원천의 한 묶음을 조직 단위 잠금 안에서 처리하고, 묶음 안 레코드는 종류 순·원천 ID 순으로 정렬해 도착 순서와
 * 상관없이 같은 결과를 낸다(D13). 식별 연결은 검증 연결 → 이메일 해시 → 전화 해시 순이고 반대 근거 (a)~(e)가 하나라도
 * 있으면 자동으로 잇지 않는다. 통합은 별칭으로만 하고 주문·Case·VOC 원장 행은 옮기지 않는다(D11).
 */
@Service
public class CdpService {
    static final Set<String> SOURCE_SYSTEMS = Set.of("CRM", "COMMERCE", "INTERACTION");
    static final Set<String> RECORD_KINDS = Set.of("MEMBER", "GUEST", "CONTACT");
    static final Set<String> CATEGORIES = Set.of("FOOD", "APPAREL", "HOME_APPLIANCE", "COSMETICS", "KITCHEN");
    static final Set<String> RETURN_REASONS = Set.of("SIZE", "DEFECT", "DAMAGED", "WRONG_ITEM", "CHANGE_OF_MIND", "OTHER");
    static final Set<String> FULFILLMENT_STATUSES = Set.of("READY", "SHIPPED", "DELIVERED", "CANCELED");
    static final Set<String> CONFIRMED_RULES = Set.of("SOURCE_ID", "EMAIL", "PHONE", "NEW_PROFILE", "MANUAL");
    private static final int LOCK_NAMESPACE = 7001;

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final IdentityHasher hasher;
    private final TransactionTemplate tx;
    private final com.relayops.voc.SafetyFlagRecorder safetyFlags;

    public CdpService(JdbcTemplate db, ObjectMapper json, IdentityHasher hasher, PlatformTransactionManager transactions,
                      com.relayops.voc.SafetyFlagRecorder safetyFlags) {
        this.safetyFlags = safetyFlags;
        this.db = db;
        this.json = json;
        this.hasher = hasher;
        this.tx = new TransactionTemplate(transactions);
    }

    // ── 권한 (CONTRACTS 10.4, 설계 v6 D3) ─────────────────────────────

    public Actor member(long org, long actorId) {
        List<String> roles = db.queryForList(
                "SELECT role FROM organization_members WHERE organization_id=? AND user_id=?", String.class, org, actorId);
        if (roles.isEmpty()) throw forbidden("조직 구성원 권한이 없습니다.");
        return new Actor(org, actorId, Actor.ActorType.USER, Actor.Role.valueOf(roles.get(0)));
    }

    static boolean isAdminOrManager(Actor actor) {
        return actor.role() == Actor.Role.ADMIN || actor.role() == Actor.Role.MANAGER;
    }

    private static void requireIngestor(Actor actor) {
        if (!isAdminOrManager(actor)) throw forbidden("수집 실행과 수집 기록 조회는 운영 관리자·팀장만 할 수 있습니다.");
    }

    private static void requireCustomerReader(Actor actor) {
        if (actor.role() == Actor.Role.PLANNER) throw forbidden("기획자는 고객 목록·Customer 360을 볼 수 없습니다.");
    }

    private static void requireIdentityDecider(Actor actor) {
        if (!isAdminOrManager(actor) && actor.role() != Actor.Role.CX_MANAGER) {
            throw forbidden("식별 충돌 결정은 팀장·CS/CX 관리자만 할 수 있습니다.");
        }
    }

    // ── 작업자 목록 ────────────────────────────────────────────────────

    public record MemberView(long id, String displayName, String role, boolean availableForAssignment) {}

    public List<MemberView> members(long org, long actorId) {
        member(org, actorId);
        return db.query("""
                SELECT u.id, u.display_name, m.role, m.available_for_assignment
                FROM organization_members m JOIN users u ON u.id=m.user_id
                WHERE m.organization_id=? ORDER BY u.id
                """, (rs, n) -> new MemberView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4)), org);
    }

    // ── 수집 (10.1) ───────────────────────────────────────────────────

    public JsonNode ingest(long org, long actorId, JsonNode request) {
        requireIngestor(member(org, actorId));
        String sourceSystem = text(request, "sourceSystem");
        String batchKey = text(request, "batchKey");
        if (sourceSystem == null || !SOURCE_SYSTEMS.contains(sourceSystem)) {
            throw badRequest("INVALID_SOURCE_SYSTEM", "sourceSystem은 CRM·COMMERCE·INTERACTION 중 하나입니다.");
        }
        if (batchKey == null || batchKey.isBlank() || batchKey.length() > 120) {
            throw badRequest("INVALID_BATCH_KEY", "batchKey가 필요합니다(120자 이하).");
        }
        return tx.execute(status -> {
            lockOrganization(org);
            Integer exists = db.queryForObject("SELECT count(*) FROM cdp_ingestion_runs WHERE organization_id=? AND source_system=? AND batch_key=?",
                    Integer.class, org, sourceSystem, batchKey);
            if (exists != null && exists > 0) {
                throw new ApiException(HttpStatus.CONFLICT, "INGESTION_BATCH_DUPLICATE", "이미 받은 묶음입니다. 수집 기록 조회로 결과를 확인하세요.");
            }
            long runId = db.queryForObject("""
                    INSERT INTO cdp_ingestion_runs(organization_id, source_system, batch_key, requested_by, status)
                    VALUES (?,?,?,?, 'COMPLETED') RETURNING id
                    """, Long.class, org, sourceSystem, batchKey, actorId);
            Batch batch = new Batch(org, runId, sourceSystem);
            ingestProducts(batch, sorted(request.path("products"), "sku"));
            ingestCustomers(batch, sorted(request.path("customers"), "sourceCustomerId"));
            ingestOrders(batch, sorted(request.path("orders"), "sourceOrderId"));
            ingestReviews(batch, sorted(request.path("reviews"), "sourceReviewId"));
            ingestChats(batch, sorted(request.path("chats"), "sourceChatId"));
            ObjectNode result = batch.result();
            db.update("UPDATE cdp_ingestion_runs SET result=CAST(? AS jsonb) WHERE id=?", write(result), runId);
            return runView(org, runId, true);
        });
    }

    private final class Batch {
        final long org;
        final long runId;
        final String sourceSystem;
        final Map<String, Integer> created = new LinkedHashMap<>();
        final Map<String, Integer> duplicates = new LinkedHashMap<>();
        final ArrayNode rejected = json.createArrayNode();
        int matched;
        int newProfiles;
        int reviewRequired;

        Batch(long org, long runId, String sourceSystem) {
            this.org = org;
            this.runId = runId;
            this.sourceSystem = sourceSystem;
            for (String kind : List.of("products", "customers", "orders", "reviews", "vocSources")) {
                created.put(kind, 0);
                duplicates.put(kind, 0);
            }
        }

        void created(String kind) { created.merge(kind, 1, Integer::sum); }

        void duplicate(String kind) { duplicates.merge(kind, 1, Integer::sum); }

        void reject(String kind, String sourceId, String reason) {
            rejected.addObject().put("kind", kind).put("sourceId", sourceId).put("reason", reason);
        }

        ObjectNode result() {
            ObjectNode node = json.createObjectNode();
            node.put("runId", runId);
            node.set("created", json.valueToTree(created));
            node.set("duplicates", json.valueToTree(duplicates));
            node.set("rejected", rejected);
            ObjectNode identity = node.putObject("identity");
            identity.put("matched", matched).put("newProfiles", newProfiles).put("reviewRequired", reviewRequired);
            return node;
        }
    }

    private void ingestProducts(Batch batch, List<JsonNode> products) {
        for (JsonNode p : products) {
            String sku = text(p, "sku");
            String name = text(p, "name");
            String category = text(p, "category");
            if (sku == null || name == null || category == null || !CATEGORIES.contains(category)) {
                batch.reject("product", sku, "INVALID_PRODUCT");
                continue;
            }
            int inserted = db.update("""
                    INSERT INTO products(organization_id, sku, name, category, unit_cost, list_price)
                    VALUES (?,?,?,?,?,?) ON CONFLICT (organization_id, sku) DO NOTHING
                    """, batch.org, sku, name, category, longOrNull(p, "unitCost"), longOrNull(p, "listPrice"));
            if (inserted == 1) batch.created("products"); else batch.duplicate("products");
        }
    }

    private void ingestCustomers(Batch batch, List<JsonNode> customers) {
        for (JsonNode c : customers) {
            String sourceId = text(c, "sourceCustomerId");
            String kind = text(c, "recordKind");
            if (sourceId == null || kind == null || !RECORD_KINDS.contains(kind)) {
                batch.reject("customer", sourceId, "INVALID_CUSTOMER_RECORD");
                continue;
            }
            if (recordId(batch.org, batch.sourceSystem, sourceId) != null) {
                batch.duplicate("customers");
                continue;
            }
            // 검증 연결 대상이 아직 없으면 그 레코드만 거절한다(나중에 다시 보냄, D13)
            List<Long> verifiedRecords = new ArrayList<>();
            boolean missing = false;
            for (JsonNode link : c.path("verifiedLinks")) {
                Long target = recordId(batch.org, text(link, "sourceSystem"), text(link, "sourceCustomerId"));
                if (target == null) { missing = true; break; }
                verifiedRecords.add(target);
            }
            if (missing) {
                batch.reject("customer", sourceId, "VERIFIED_LINK_TARGET_MISSING");
                continue;
            }
            IdentityHasher.Hashed name = hasher.name(text(c, "displayName"));
            IdentityHasher.Hashed email = hasher.email(text(c, "email"));
            IdentityHasher.Hashed phone = hasher.phone(text(c, "phone"));
            long recordId = db.queryForObject("""
                    INSERT INTO source_customer_records(organization_id, source_system, source_customer_id, record_kind,
                        masked_name, name_hash, email_hash, masked_email, phone_hash, masked_phone,
                        email_auto_link, phone_auto_link, hash_key_version, ingestion_run_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id
                    """, Long.class, batch.org, batch.sourceSystem, sourceId, kind, name.masked(), name.hash(),
                    email.hash(), email.masked(), phone.hash(), phone.masked(), email.autoLink(), phone.autoLink(),
                    IdentityHasher.KEY_VERSION, batch.runId);
            batch.created("customers");
            String outcome = link(batch.org, new NewRecord(recordId, batch.sourceSystem, sourceId, kind, name.masked(),
                    email.autoLink() ? email.hash() : null, phone.autoLink() ? phone.hash() : null, verifiedRecords));
            if ("MEMBER".equals(kind)) {
                if (email.autoLink()) markSharedByVerifiedIds(batch.org, batch.sourceSystem, "EMAIL", email.hash());
                if (phone.autoLink()) markSharedByVerifiedIds(batch.org, batch.sourceSystem, "PHONE", phone.hash());
            }
            switch (outcome) {
                case "NEW_PROFILE" -> batch.newProfiles++;
                case "REVIEW_REQUIRED" -> batch.reviewRequired++;
                default -> batch.matched++;
            }
        }
    }

    record NewRecord(long id, String sourceSystem, String sourceCustomerId, String kind, String maskedName,
                     String emailHash, String phoneHash, List<Long> verifiedRecords) {}

    /** DOMAIN 10-4 식별 규칙. 결과로 쓴 연결 규칙을 돌려준다. */
    String link(long org, NewRecord record) {
        Set<Long> verified = new TreeSet<>();
        Set<Long> pendingGroups = new TreeSet<>();
        for (long target : record.verifiedRecords()) {
            CurrentLink current = currentLink(org, target);
            if ("REVIEW_REQUIRED".equals(current.rule())) pendingGroups.add(current.reviewGroupId());
            else verified.add(canonical(org, current.customerId()));
        }
        // RelayOps 고유 키: INTERACTION 레코드의 원천 ID가 원천 레코드 없는 기존 고객의 external_key와 같으면 검증 연결(D12)
        if ("INTERACTION".equals(record.sourceSystem())) {
            verified.addAll(db.queryForList("""
                    SELECT c.id FROM customers c WHERE c.organization_id=? AND c.external_key=?
                      AND NOT EXISTS (SELECT 1 FROM identity_links l WHERE l.organization_id=c.organization_id AND l.customer_id=c.id)
                      AND NOT EXISTS (SELECT 1 FROM customer_aliases a WHERE a.organization_id=c.organization_id AND a.alias_customer_id=c.id)
                    """, Long.class, org, record.sourceCustomerId()));
        }
        Set<Long> byEmail = record.emailHash() == null ? Set.of() : matchByIdentifier(org, "EMAIL", record.emailHash(), pendingGroups);
        Set<Long> byPhone = record.phoneHash() == null ? Set.of() : matchByIdentifier(org, "PHONE", record.phoneHash(), pendingGroups);

        Set<String> reasons = new TreeSet<>();
        if (byEmail.size() > 1 || byPhone.size() > 1) reasons.add("a");
        String rule;
        Set<Long> target;
        if (!verified.isEmpty()) {
            rule = "SOURCE_ID";
            target = verified;
            if (verified.size() > 1 || (!byEmail.isEmpty() && !verified.containsAll(byEmail))
                    || (!byPhone.isEmpty() && !verified.containsAll(byPhone))) reasons.add("b");
        } else if (!byEmail.isEmpty()) {
            rule = "EMAIL";
            target = byEmail;
            if (!byPhone.isEmpty() && !byEmail.equals(byPhone)) reasons.add("b");
        } else if (!byPhone.isEmpty()) {
            rule = "PHONE";
            target = byPhone;
        } else {
            rule = "NEW_PROFILE";
            target = Set.of();
        }
        if (target.size() == 1) {
            long customer = target.iterator().next();
            List<Long> group = aliasGroup(org, customer);
            if ("MEMBER".equals(record.kind()) && sameSourceMember(org, group, record)) reasons.add("c");
            if ("EMAIL".equals(rule) && record.phoneHash() != null) {
                Set<String> phones = identifiers(org, group, "phone_hash");
                if (!phones.isEmpty() && !phones.contains(record.phoneHash())) reasons.add("d");
            }
            if ("PHONE".equals(rule) && record.emailHash() != null) {
                Set<String> emails = identifiers(org, group, "email_hash");
                if (!emails.isEmpty() && !emails.contains(record.emailHash())) reasons.add("e");
            }
        }

        if (!reasons.isEmpty() || !pendingGroups.isEmpty()) {
            long groupId = pendingGroups.isEmpty()
                    ? db.queryForObject("INSERT INTO identity_review_groups(organization_id) VALUES (?) RETURNING id", Long.class, org)
                    : pendingGroups.iterator().next();
            long tempProfile = newProfile(org, record);
            long linkId = insertLink(org, record.id(), tempProfile, "REVIEW_REQUIRED", null, groupId, null, null, null);
            Set<Long> candidates = new LinkedHashSet<>();
            candidates.addAll(verified);
            candidates.addAll(byEmail);
            candidates.addAll(byPhone);
            // 같은 묶음의 다른 검토 대기 레코드의 임시 프로필도 후보다
            candidates.addAll(db.queryForList("""
                    SELECT l.customer_id FROM identity_links l
                    WHERE l.organization_id=? AND l.review_group_id=? AND l.link_rule='REVIEW_REQUIRED' AND l.record_id<>?
                      AND l.id = (SELECT max(x.id) FROM identity_links x WHERE x.organization_id=l.organization_id AND x.record_id=l.record_id)
                    """, Long.class, org, groupId, record.id()));
            String[] reasonArray = reasons.toArray(String[]::new);
            for (long candidate : candidates) {
                db.update("INSERT INTO identity_link_candidates(link_id, organization_id, candidate_customer_id, conflict_reasons) VALUES (?,?,?,?)",
                        ps -> {
                            ps.setLong(1, linkId);
                            ps.setLong(2, org);
                            ps.setLong(3, candidate);
                            ps.setArray(4, ps.getConnection().createArrayOf("varchar", reasonArray));
                        });
            }
            return "REVIEW_REQUIRED";
        }
        if ("NEW_PROFILE".equals(rule)) {
            insertLink(org, record.id(), newProfile(org, record), "NEW_PROFILE", null, null, null, null, null);
            return rule;
        }
        long customer = target.iterator().next();
        String evidence = switch (rule) {
            case "SOURCE_ID" -> "VERIFIED_ID";
            case "EMAIL" -> byPhone.contains(customer) ? "EMAIL_AND_PHONE" : "EMAIL_ONLY";
            default -> "PHONE_ONLY";
        };
        insertLink(org, record.id(), customer, rule, evidence, null, null, null, null);
        return rule;
    }

    /** 확정 연결 레코드 중 같은 식별자의 기준 고객. 검토 대기 레코드가 같은 식별자를 쓰면 그 묶음을 모은다(D10). */
    private Set<Long> matchByIdentifier(long org, String kind, String hash, Set<Long> pendingGroups) {
        String column = kind.equals("EMAIL") ? "email_hash" : "phone_hash";
        String autoLink = kind.equals("EMAIL") ? "email_auto_link" : "phone_auto_link";
        Integer ambiguous = db.queryForObject("SELECT count(*) FROM identity_ambiguous_identifiers WHERE organization_id=? AND identifier_kind=? AND identifier_hash=?",
                Integer.class, org, kind, hash);
        if (ambiguous != null && ambiguous > 0) return Set.of();
        Set<Long> customers = new TreeSet<>();
        db.query("""
                SELECT l.customer_id, l.link_rule, l.review_group_id FROM source_customer_records r
                JOIN LATERAL (SELECT customer_id, link_rule, review_group_id FROM identity_links x
                              WHERE x.organization_id=r.organization_id AND x.record_id=r.id ORDER BY x.id DESC LIMIT 1) l ON TRUE
                WHERE r.organization_id=? AND r.%s=? AND r.%s
                """.formatted(column, autoLink), rs -> {
            if ("REVIEW_REQUIRED".equals(rs.getString(2))) pendingGroups.add(rs.getLong(3));
            else customers.add(rs.getLong(1));
        }, org, hash);
        Set<Long> canonical = new TreeSet<>();
        for (long customer : customers) canonical.add(canonical(org, customer));
        return canonical;
    }

    private boolean sameSourceMember(long org, List<Long> group, NewRecord record) {
        return !db.queryForList("""
                SELECT r.id FROM source_customer_records r
                JOIN LATERAL (SELECT customer_id, link_rule FROM identity_links x WHERE x.organization_id=r.organization_id AND x.record_id=r.id ORDER BY x.id DESC LIMIT 1) l ON TRUE
                WHERE r.organization_id=? AND r.source_system=? AND r.record_kind='MEMBER' AND r.id<>?
                  AND l.link_rule<>'REVIEW_REQUIRED' AND l.customer_id = ANY(?)
                """, Long.class, org, record.sourceSystem(), record.id(), longArray(group)).isEmpty();
    }

    /**
     * 대상 고객의 기존 레코드 식별자. 새 레코드와 같은 기준으로 자리표시 값(0000…, test@ 등)·050 안심번호는 빼고 비교한다
     * (설계 v6 D5·D9: 자동 연결에 쓰지 않는 값은 반대 근거 (d)·(e)의 비교에도 쓰지 않는다).
     */
    private Set<String> identifiers(long org, List<Long> group, String column) {
        String autoLink = column.equals("email_hash") ? "email_auto_link" : "phone_auto_link";
        return new TreeSet<>(db.queryForList("""
                SELECT DISTINCT r.%s FROM source_customer_records r
                JOIN LATERAL (SELECT customer_id, link_rule FROM identity_links x WHERE x.organization_id=r.organization_id AND x.record_id=r.id ORDER BY x.id DESC LIMIT 1) l ON TRUE
                WHERE r.organization_id=? AND r.%s IS NOT NULL AND r.%s AND l.link_rule<>'REVIEW_REQUIRED' AND l.customer_id = ANY(?)
                """.formatted(column, column, autoLink), String.class, org, longArray(group)));
    }

    private long newProfile(long org, NewRecord record) {
        String name = record.maskedName() == null ? "고객" : record.maskedName();
        return db.queryForObject("INSERT INTO customers(organization_id, external_key, name) VALUES (?,?,?) RETURNING id",
                Long.class, org, record.sourceSystem() + ":" + record.sourceCustomerId(), name);
    }

    private long insertLink(long org, long recordId, long customerId, String rule, String evidence, Long groupId,
                            String decision, Long decidedBy, String reason) {
        return db.queryForObject("""
                INSERT INTO identity_links(organization_id, record_id, customer_id, link_rule, link_evidence, review_group_id,
                    decision, decided_by, reason) VALUES (?,?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, org, recordId, customerId, rule, evidence, groupId, decision, decidedBy, reason);
    }

    record CurrentLink(long linkId, long customerId, String rule, String evidence, Long reviewGroupId) {}

    private CurrentLink currentLink(long org, long recordId) {
        return db.queryForObject("""
                SELECT id, customer_id, link_rule, link_evidence, review_group_id FROM identity_links
                WHERE organization_id=? AND record_id=? ORDER BY id DESC LIMIT 1
                """, (rs, n) -> new CurrentLink(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                (Long) rs.getObject(5)), org, recordId);
    }

    /** 별칭 고객이면 현재 기준 고객, 아니면 자기 자신(D11: 별칭은 한 단계). */
    public long canonical(long org, long customerId) {
        List<Long> rows = db.queryForList("""
                SELECT canonical_customer_id FROM customer_aliases WHERE organization_id=? AND alias_customer_id=? ORDER BY id DESC LIMIT 1
                """, Long.class, org, customerId);
        return rows.isEmpty() ? customerId : rows.get(0);
    }

    /** 기준 고객과 그 고객을 가리키는 별칭 고객 전체. */
    public List<Long> aliasGroup(long org, long canonicalId) {
        List<Long> group = new ArrayList<>(List.of(canonicalId));
        group.addAll(db.queryForList("""
                SELECT a.alias_customer_id FROM customer_aliases a
                WHERE a.organization_id=? AND a.id = (SELECT max(b.id) FROM customer_aliases b WHERE b.organization_id=a.organization_id AND b.alias_customer_id=a.alias_customer_id)
                  AND a.canonical_customer_id=?
                """, Long.class, org, canonicalId));
        return group;
    }

    private Long recordId(long org, String sourceSystem, String sourceCustomerId) {
        if (sourceSystem == null || sourceCustomerId == null) return null;
        List<Long> rows = db.queryForList("SELECT id FROM source_customer_records WHERE organization_id=? AND source_system=? AND source_customer_id=?",
                Long.class, org, sourceSystem, sourceCustomerId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void ingestOrders(Batch batch, List<JsonNode> orders) {
        for (JsonNode o : orders) {
            String sourceOrderId = text(o, "sourceOrderId");
            if (sourceOrderId == null) { batch.reject("order", null, "INVALID_ORDER"); continue; }
            Integer existing = db.queryForObject("SELECT count(*) FROM orders WHERE organization_id=? AND source_system=? AND source_order_id=?",
                    Integer.class, batch.org, batch.sourceSystem, sourceOrderId);
            if (existing != null && existing > 0) { batch.duplicate("orders"); continue; }
            Long record = recordId(batch.org, batch.sourceSystem, text(o, "sourceCustomerId"));
            if (record == null) { batch.reject("order", sourceOrderId, "CUSTOMER_RECORD_MISSING"); continue; }
            JsonNode ret = o.path("return");
            if (ret.isObject() && text(ret, "refundedAt") != null && text(ret, "receivedAt") == null) {
                // MVP 1 환불 법정 기한의 기산점이 도착일이라 환불 시각만 있는 반품은 받지 않는다(AC-VOC-33)
                batch.reject("order", sourceOrderId, "RETURN_RECEIVED_AT_REQUIRED");
                continue;
            }
            Instant orderedAt = instant(o, "orderedAt");
            if (orderedAt == null) { batch.reject("order", sourceOrderId, "INVALID_ORDERED_AT"); continue; }
            List<long[]> items = new ArrayList<>();
            boolean unknownProduct = false;
            long itemTotal = 0;
            for (JsonNode item : o.path("items")) {
                Long product = productId(batch.org, text(item, "sku"));
                int quantity = item.path("quantity").asInt(0);
                long unitPrice = item.path("unitPrice").asLong(-1);
                if (product == null || quantity <= 0 || unitPrice < 0) { unknownProduct = true; break; }
                items.add(new long[]{product, quantity, unitPrice});
                itemTotal += quantity * unitPrice;
            }
            if (unknownProduct || items.isEmpty()) { batch.reject("order", sourceOrderId, "INVALID_ORDER_ITEMS"); continue; }
            long amount = o.path("payment").path("amount").asLong(itemTotal);
            if (amount <= 0) { batch.reject("order", sourceOrderId, "INVALID_PAYMENT"); continue; }
            JsonNode cancellation = o.path("cancellation");
            Instant canceledAt = cancellation.isObject() ? instant(cancellation, "canceledAt") : null;
            JsonNode fulfillment = o.path("fulfillment");
            String fulfillmentStatus = text(fulfillment, "status");
            if (fulfillmentStatus != null && !FULFILLMENT_STATUSES.contains(fulfillmentStatus)) {
                batch.reject("order", sourceOrderId, "INVALID_FULFILLMENT_STATUS");
                continue;
            }
            String reasonCode = ret.isObject() ? text(ret, "reasonCode") : null;
            if (reasonCode != null && !RETURN_REASONS.contains(reasonCode)) {
                batch.reject("order", sourceOrderId, "INVALID_RETURN_REASON");
                continue;
            }
            long customerId = currentLink(batch.org, record).customerId();
            long orderId = db.queryForObject("""
                    INSERT INTO orders(organization_id, customer_id, order_number, status, amount, ordered_at, canceled_at,
                        source_system, source_order_id) VALUES (?,?,?,?,?,?,?,?,?) RETURNING id
                    """, Long.class, batch.org, customerId, sourceOrderId, canceledAt == null ? "PAID" : "CANCELED", amount,
                    Timestamp.from(orderedAt), ts(canceledAt), batch.sourceSystem, sourceOrderId);
            for (long[] item : items) {
                db.update("""
                        INSERT INTO order_items(organization_id, order_id, product_name, quantity, unit_price, product_id, unit_cost, status)
                        SELECT ?, ?, p.name, ?, ?, p.id, p.unit_cost, ? FROM products p WHERE p.id=?
                        """, batch.org, orderId, item[1], item[2], canceledAt == null ? "ACTIVE" : "CANCELED", item[0]);
            }
            Instant refundedAt = ret.isObject() ? instant(ret, "refundedAt") : null;
            db.update("INSERT INTO payments(order_id, organization_id, status, amount) VALUES (?,?,?,?)", orderId, batch.org,
                    canceledAt != null || refundedAt != null ? "REFUNDED" : "PAID", amount);
            if (fulfillmentStatus != null) {
                db.update("INSERT INTO fulfillments(order_id, organization_id, status, shipped_at, delivered_at) VALUES (?,?,?,?,?)",
                        orderId, batch.org, fulfillmentStatus, ts(instant(fulfillment, "shippedAt")), ts(instant(fulfillment, "deliveredAt")));
            }
            if (ret.isObject()) {
                Long returnProduct = productId(batch.org, text(ret, "productSku"));
                if (returnProduct == null && items.size() == 1) returnProduct = items.get(0)[0];
                Instant requestedAt = instant(ret, "requestedAt");
                db.update("""
                        INSERT INTO order_returns(order_id, organization_id, requested_at, received_at, refunded_at, reason_code, refund_amount, return_product_id)
                        VALUES (?,?,?,?,?,?,?,?)
                        """, orderId, batch.org, ts(requestedAt == null ? orderedAt : requestedAt), ts(instant(ret, "receivedAt")),
                        ts(refundedAt), reasonCode, longOrNull(ret, "refundAmount"), returnProduct);
                // 고객이 쓴 반품 사유 글만 원천이다. 사유 코드만 있으면 맥락으로만 남긴다(D17·D18)
                vocSource(batch, "RETURN_REASON", "return:" + sourceOrderId, text(ret, "reasonText"),
                        requestedAt == null ? orderedAt : requestedAt, customerId, orderId, returnProduct, record,
                        reasonCode == null ? null : "RETURN_REASON_CODE", reasonCode, null);
            }
            if (canceledAt != null) {
                vocSource(batch, "CANCELLATION_REASON", "cancel:" + sourceOrderId, text(cancellation, "reasonText"), canceledAt,
                        customerId, orderId, items.size() == 1 ? items.get(0)[0] : null, record, null, null, null);
            }
            batch.created("orders");
        }
    }

    private void ingestReviews(Batch batch, List<JsonNode> reviews) {
        for (JsonNode r : reviews) {
            String sourceId = text(r, "sourceReviewId");
            int rating = r.path("rating").asInt(0);
            Long product = productId(batch.org, text(r, "sku"));
            Instant writtenAt = instant(r, "writtenAt");
            if (sourceId == null || product == null || rating < 1 || rating > 5 || writtenAt == null) {
                batch.reject("review", sourceId, "INVALID_REVIEW");
                continue;
            }
            Long order = null;
            String sourceOrderId = text(r, "sourceOrderId");
            if (sourceOrderId != null) {
                List<Long> rows = db.queryForList("SELECT id FROM orders WHERE organization_id=? AND source_system=? AND source_order_id=?",
                        Long.class, batch.org, batch.sourceSystem, sourceOrderId);
                order = rows.isEmpty() ? null : rows.get(0);
            }
            Long record = recordId(batch.org, batch.sourceSystem, text(r, "sourceCustomerId"));
            String body = text(r, "text");
            int inserted = db.update("""
                    INSERT INTO product_reviews(organization_id, source_system, source_review_id, product_id, order_id,
                        source_customer_record_id, rating, body, written_at, ingestion_run_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT (organization_id, source_system, source_review_id) DO NOTHING
                    """, batch.org, batch.sourceSystem, sourceId, product, order, record, rating,
                    body == null || body.isBlank() ? null : body, Timestamp.from(writtenAt), batch.runId);
            if (inserted == 1) {
                batch.created("reviews");
                // 글이 있는 후기만 원천이다. 별점만 있는 후기는 맥락으로만 남긴다(D18)
                Long customer = record == null ? null : currentLink(batch.org, record).customerId();
                vocSource(batch, "PRODUCT_REVIEW", "review:" + sourceId, body, writtenAt, customer, order, product, record, null, null, null);
            } else batch.duplicate("reviews");
        }
    }

    /** 외부 상담 기록(D17): 고객 메시지만 2-1과 같은 방식으로 이어 붙인 SUPPORT_REQUEST 원천. 문의 이유는 수집값(D24). */
    private void ingestChats(Batch batch, List<JsonNode> chats) {
        for (JsonNode chat : chats) {
            String chatId = text(chat, "sourceChatId");
            Instant closedAt = instant(chat, "closedAt");
            Long record = recordId(batch.org, batch.sourceSystem, text(chat, "sourceCustomerId"));
            if (chatId == null || closedAt == null) { batch.reject("chat", chatId, "INVALID_CHAT"); continue; }
            if (record == null) { batch.reject("chat", chatId, "CUSTOMER_RECORD_MISSING"); continue; }
            StringBuilder text = new StringBuilder();
            ArrayNode segments = json.createArrayNode();
            int position = 0;
            int index = 0;
            for (JsonNode message : chat.path("messages")) {
                index++;
                String body = text(message, "body");
                if (!"CUSTOMER".equals(text(message, "senderType")) || body == null || body.isBlank()) continue;
                if (!text.isEmpty()) {
                    text.append(SEPARATOR);
                    position += SEPARATOR.length();
                }
                int length = body.codePointCount(0, body.length());
                segments.addObject().put("messageIndex", index).put("start", position).put("end", position + length);
                text.append(body);
                position += length;
            }
            Long order = null;
            String sourceOrderId = text(chat, "sourceOrderId");
            if (sourceOrderId != null) {
                List<Long> rows = db.queryForList("SELECT id FROM orders WHERE organization_id=? AND source_order_id=? ORDER BY id LIMIT 1",
                        Long.class, batch.org, sourceOrderId);
                order = rows.isEmpty() ? null : rows.get(0);
            }
            Long product = order == null ? null : singleProduct(batch.org, order);
            String reason = text(chat, "contactReasonCode");
            vocSource(batch, "SUPPORT_REQUEST", "chat:" + chatId, text.toString(), closedAt, currentLink(batch.org, record).customerId(),
                    order, product, record, reason == null ? null : "CS_TYPE", reason, segments);
        }
    }

    static final String SEPARATOR = "\n\n";

    private Long singleProduct(long org, long orderId) {
        List<Long> rows = db.queryForList("SELECT product_id FROM order_items WHERE organization_id=? AND order_id=?", Long.class, org, orderId);
        return rows.size() == 1 ? rows.get(0) : null;
    }

    private void vocSource(Batch batch, String type, String recordId, String text, Instant occurredAt, Long customerId, Long orderId,
                           Long productId, Long sourceRecordId, String reasonKind, String reasonCode, ArrayNode segments) {
        if (text == null || text.isBlank()) return;
        List<Long> ids = db.queryForList("""
                INSERT INTO voc_sources(organization_id, source_type, source_system, source_record_id, original_text, message_segments,
                    occurred_at, customer_id, order_id, product_id, source_customer_record_id, contact_reason_kind, contact_reason_code)
                VALUES (?,?,?,?,?,CAST(? AS jsonb),?,?,?,?,?,?,?)
                ON CONFLICT (organization_id, source_system, source_record_id) DO NOTHING RETURNING id
                """, Long.class, batch.org, type, batch.sourceSystem, recordId, text, segments == null ? "[]" : segments.toString(),
                Timestamp.from(occurredAt), customerId, orderId, productId, sourceRecordId, reasonKind, reasonCode);
        if (ids.isEmpty()) { batch.duplicate("vocSources"); return; }
        batch.created("vocSources");
        // 안전 표현 기록은 원천 수집 때 만든다(설계 v6 D21, 목록 조회는 읽기만)
        safetyFlags.record(batch.org, ids.get(0), text);
    }

    private Long productId(long org, String sku) {
        if (sku == null) return null;
        List<Long> rows = db.queryForList("SELECT id FROM products WHERE organization_id=? AND sku=?", Long.class, org, sku);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ── 수집 기록 조회 (10.8.3 U2) ────────────────────────────────────

    public Map<String, Object> ingestionRuns(long org, long actorId, String sourceSystem, String batchKey, Integer page, Integer size) {
        requireIngestor(member(org, actorId));
        int p = page(page);
        int s = size(size);
        List<Object> args = new ArrayList<>(List.of(org));
        StringBuilder where = new StringBuilder("organization_id=?");
        if (sourceSystem != null && !sourceSystem.isBlank()) { where.append(" AND source_system=?"); args.add(sourceSystem); }
        if (batchKey != null && !batchKey.isBlank()) { where.append(" AND batch_key=?"); args.add(batchKey); }
        long total = db.queryForObject("SELECT count(*) FROM cdp_ingestion_runs WHERE " + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add(p * s);
        List<JsonNode> items = db.queryForList("SELECT id FROM cdp_ingestion_runs WHERE " + where
                + " ORDER BY received_at DESC, id DESC LIMIT ? OFFSET ?", Long.class, pageArgs.toArray())
                .stream().map(id -> runView(org, id, false)).toList();
        Map<String, Object> view = page(items, total, p, s);
        // 10.8.1: 수집 기록 목록은 마지막 수집 실행과 입력 건수(조건과 무관한 이 조직의 수집 실행 수)를 싣는다
        view.put("lastRun", lastIngestion(org));
        view.put("inputCount", db.queryForObject("SELECT count(*) FROM cdp_ingestion_runs WHERE organization_id=?", Long.class, org));
        return view;
    }

    public JsonNode ingestionRun(long org, long actorId, long runId) {
        requireIngestor(member(org, actorId));
        return runView(org, runId, true);
    }

    private JsonNode runView(long org, long runId, boolean detail) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT source_system, batch_key, requested_by, status, result, received_at FROM cdp_ingestion_runs WHERE organization_id=? AND id=?",
                org, runId);
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "수집 기록을 찾을 수 없습니다.");
        Map<String, Object> row = rows.get(0);
        ObjectNode result = (ObjectNode) read(String.valueOf(row.get("result")));
        ObjectNode view = json.createObjectNode();
        view.put("runId", runId);
        view.put("sourceSystem", (String) row.get("source_system"));
        view.put("batchKey", (String) row.get("batch_key"));
        view.put("receivedAt", ((Timestamp) row.get("received_at")).toInstant().toString());
        view.put("requestedBy", ((Number) row.get("requested_by")).longValue());
        view.put("status", (String) row.get("status"));
        view.set("created", result.path("created"));
        view.set("duplicates", result.path("duplicates"));
        if (detail) view.set("rejected", result.path("rejected").isMissingNode() ? json.createArrayNode() : result.path("rejected"));
        else view.put("rejectedCount", result.path("rejected").size());
        view.set("identity", result.path("identity"));
        return view;
    }

    // ── 기준 고객 검색과 Customer 360 (10.8.3, D14) ────────────────────

    public Map<String, Object> customers(long org, long actorId, String q, Integer page, Integer size) {
        requireCustomerReader(member(org, actorId));
        if (q == null || q.isBlank()) throw badRequest("QUERY_REQUIRED", "검색어 q가 필요합니다.");
        String query = q.strip();
        int p = page(page);
        int s = size(size);
        // 원천 고객 ID·external_key로 찾거나, 가린 이름이 같은 고객. 별칭 고객은 기준 고객으로 돌린다
        Map<Long, Long> matched = new LinkedHashMap<>();
        for (long id : db.queryForList("""
                SELECT DISTINCT l.customer_id FROM source_customer_records r
                JOIN LATERAL (SELECT customer_id FROM identity_links x WHERE x.organization_id=r.organization_id AND x.record_id=r.id ORDER BY x.id DESC LIMIT 1) l ON TRUE
                WHERE r.organization_id=? AND r.source_customer_id=?
                """, Long.class, org, query)) matched.putIfAbsent(canonical(org, id), id);
        db.query("SELECT id, name, external_key FROM customers WHERE organization_id=? ORDER BY id", rs -> {
            long id = rs.getLong(1);
            String name = rs.getString(2);
            if (query.equals(rs.getString(3)) || query.equals(IdentityHasher.maskName(IdentityHasher.normalizeName(name)))) {
                matched.putIfAbsent(canonical(org, id), id);
            }
        }, org);
        List<Map<String, Object>> all = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : matched.entrySet()) {
            long canonicalId = entry.getKey();
            List<Long> group = aliasGroup(org, canonicalId);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("customerId", canonicalId);
            item.put("maskedName", maskedCustomerName(org, canonicalId));
            item.put("sourceRefs", db.query("""
                    SELECT r.source_system, r.source_customer_id, r.record_kind FROM source_customer_records r
                    JOIN LATERAL (SELECT customer_id FROM identity_links x WHERE x.organization_id=r.organization_id AND x.record_id=r.id ORDER BY x.id DESC LIMIT 1) l ON TRUE
                    WHERE r.organization_id=? AND l.customer_id = ANY(?) ORDER BY r.source_system, r.source_customer_id
                    """, (rs, n) -> Map.of("sourceSystem", rs.getString(1), "sourceCustomerId", rs.getString(2), "recordKind", rs.getString(3)),
                    org, longArray(group)));
            Timestamp last = db.queryForObject("SELECT max(ordered_at) FROM orders WHERE organization_id=? AND customer_id = ANY(?)",
                    Timestamp.class, org, longArray(group));
            item.put("lastOrderedAt", last == null ? null : last.toInstant().toString());
            if (entry.getValue() != canonicalId) item.put("redirectedFrom", entry.getValue());
            all.add(item);
        }
        all.sort(Comparator.comparing((Map<String, Object> m) -> (String) m.get("lastOrderedAt"), Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(m -> (Long) m.get("customerId")));
        List<Map<String, Object>> items = all.stream().skip((long) p * s).limit(s).toList();
        return page(items, all.size(), p, s);
    }

    public Map<String, Object> profile(long org, long actorId, long customerId) {
        Actor actor = member(org, actorId);
        requireCustomerReader(actor);
        Integer exists = db.queryForObject("SELECT count(*) FROM customers WHERE organization_id=? AND id=?", Integer.class, org, customerId);
        if (exists == null || exists == 0) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "고객을 찾을 수 없습니다.");
        long canonicalId = canonical(org, customerId);
        List<Long> group = aliasGroup(org, canonicalId);
        Long[] ids = longArray(group);
        Map<String, Object> view = new LinkedHashMap<>();
        Map<String, Object> customer = new LinkedHashMap<>();
        customer.put("id", canonicalId);
        customer.put("maskedName", maskedCustomerName(org, canonicalId));
        List<Map<String, Object>> contact = db.queryForList("""
                SELECT r.masked_email, r.masked_phone FROM source_customer_records r
                JOIN LATERAL (SELECT customer_id FROM identity_links x WHERE x.organization_id=r.organization_id AND x.record_id=r.id ORDER BY x.id DESC LIMIT 1) l ON TRUE
                WHERE r.organization_id=? AND l.customer_id = ANY(?) ORDER BY r.id
                """, org, ids);
        customer.put("maskedEmail", contact.stream().map(m -> m.get("masked_email")).filter(v -> v != null).findFirst().orElse(null));
        customer.put("maskedPhone", contact.stream().map(m -> m.get("masked_phone")).filter(v -> v != null).findFirst()
                .orElseGet(() -> db.queryForObject("SELECT phone_masked FROM customers WHERE id=?", String.class, canonicalId)));
        view.put("customer", customer);
        view.put("redirectedFrom", canonicalId == customerId ? null : customerId);
        view.put("sourceRecords", db.query("""
                SELECT r.id, r.source_system, r.source_customer_id, r.record_kind, l.link_rule, l.link_evidence FROM source_customer_records r
                JOIN LATERAL (SELECT customer_id, link_rule, link_evidence FROM identity_links x WHERE x.organization_id=r.organization_id AND x.record_id=r.id ORDER BY x.id DESC LIMIT 1) l ON TRUE
                WHERE r.organization_id=? AND l.customer_id = ANY(?) ORDER BY r.id
                """, (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("recordId", rs.getLong(1));
            m.put("sourceSystem", rs.getString(2));
            m.put("sourceCustomerId", rs.getString(3));
            m.put("recordKind", rs.getString(4));
            m.put("linkRule", rs.getString(5));
            m.put("linkStatus", "REVIEW_REQUIRED".equals(rs.getString(5)) ? "REVIEW_REQUIRED" : "LINKED");
            m.put("linkEvidence", rs.getString(6));
            return m;
        }, org, ids));
        view.put("orders", db.query("""
                SELECT o.id, o.ordered_at, o.status, o.canceled_at, f.status AS fulfillment_status, r.requested_at, r.reason_code, r.refunded_at
                FROM orders o LEFT JOIN fulfillments f ON f.order_id=o.id LEFT JOIN order_returns r ON r.order_id=o.id
                WHERE o.organization_id=? AND o.customer_id = ANY(?) ORDER BY o.ordered_at DESC, o.id DESC
                """, (rs, n) -> {
            long orderId = rs.getLong(1);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("orderId", orderId);
            m.put("orderedAt", rs.getTimestamp(2).toInstant().toString());
            String fulfillment = rs.getString(5);
            m.put("status", "CANCELED".equals(rs.getString(3)) ? "CANCELED" : fulfillment == null ? rs.getString(3) : fulfillment);
            m.put("items", db.query("SELECT product_name, quantity FROM order_items WHERE organization_id=? AND order_id=? ORDER BY id",
                    (ir, i) -> Map.of("productName", ir.getString(1), "quantity", ir.getInt(2)), org, orderId));
            m.put("canceledAt", rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant().toString());
            if (rs.getTimestamp(6) == null) m.put("return", null);
            else {
                Map<String, Object> ret = new LinkedHashMap<>();
                ret.put("requestedAt", rs.getTimestamp(6).toInstant().toString());
                ret.put("reasonCode", rs.getString(7));
                ret.put("refundedAt", rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toInstant().toString());
                m.put("return", ret);
            }
            return m;
        }, org, ids));
        view.put("cases", db.query("""
                SELECT c.id, c.created_at, (SELECT max(h.created_at) FROM conversation_status_history h WHERE h.conversation_id=c.id AND h.to_status='CLOSED'), c.resolution_outcome,
                       (SELECT a.cs_type FROM ax_analysis_runs a WHERE a.conversation_id=c.id AND a.cs_type IS NOT NULL ORDER BY a.id DESC LIMIT 1)
                FROM conversations c WHERE c.organization_id=? AND c.customer_id = ANY(?) ORDER BY c.created_at DESC, c.id DESC
                """, (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("caseId", rs.getLong(1));
            m.put("openedAt", rs.getTimestamp(2).toInstant().toString());
            m.put("closedAt", rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant().toString());
            m.put("csType", rs.getString(5));
            m.put("resolution", rs.getString(4));
            m.put("origin", "RELAYOPS");
            return m;
        }, org, ids));
        // 수집한 외부 상담 기록은 "수집 원천(과거 시각)"으로 따로 표시한다(U1)
        @SuppressWarnings("unchecked") List<Map<String, Object>> cases = (List<Map<String, Object>>) view.get("cases");
        List<Map<String, Object>> allCases = new ArrayList<>(cases);
        allCases.addAll(db.query("""
                SELECT id, occurred_at, contact_reason_code FROM voc_sources
                WHERE organization_id=? AND customer_id = ANY(?) AND source_type='SUPPORT_REQUEST' AND conversation_id IS NULL
                ORDER BY occurred_at DESC, id DESC
                """, (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("caseId", null);
            m.put("sourceId", rs.getLong(1));
            m.put("openedAt", null);
            m.put("closedAt", rs.getTimestamp(2).toInstant().toString());
            m.put("csType", rs.getString(3));
            m.put("resolution", null);
            m.put("origin", "IMPORTED");
            return m;
        }, org, ids));
        view.put("cases", allCases);
        Map<String, Object> byType = new LinkedHashMap<>();
        db.query("SELECT source_type, count(*) FROM voc_sources WHERE organization_id=? AND customer_id = ANY(?) GROUP BY source_type ORDER BY source_type",
                rs -> { byType.put(rs.getString(1), rs.getLong(2)); }, org, ids);
        view.put("vocSources", Map.of("count", byType.values().stream().mapToLong(v -> (Long) v).sum(), "byType", byType));
        // 고객 가치·세그먼트·VIP 기준 충족은 대표·운영 관리자·마케팅 담당자에게만(허용 목록, 결정사항 D31). 그 밖의 직책에는 칸 자체를 주지 않는다
        if (actor.canSeeCustomerValue()) {
            Map<String, Object> value = new LinkedHashMap<>();
            // 최근 고객 가치 실행의 이 기준 고객 스냅샷(설계 v6 D14·D35~D39). 상담사에게는 이 블록 전체를 주지 않는다
            List<Map<String, Object>> snap = db.queryForList("""
                    SELECT r.id AS run_id, r.as_of, v.revenue, v.cost, v.contribution, v.contribution_12m, v.completed_orders,
                           v.recency_days, v.frequency, v.monetary, v.r_score, v.f_score, v.m_score
                    FROM customer_value_runs r JOIN customer_value_snapshots v ON v.run_id=r.id
                    WHERE r.organization_id=? AND v.customer_id=? AND r.id=(SELECT max(id) FROM customer_value_runs WHERE organization_id=?)""",
                    org, canonicalId, org);
            if (snap.isEmpty()) {
                value.put("latestSnapshot", null);
                value.put("segments", List.of());
            } else {
                Map<String, Object> v = new LinkedHashMap<>(snap.get(0));
                v.put("as_of", ((Timestamp) v.get("as_of")).toInstant().toString());
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("runId", v.get("run_id"));
                out.put("asOf", v.get("as_of"));
                out.put("revenue", v.get("revenue"));
                out.put("cost", v.get("cost"));
                out.put("contribution", v.get("contribution"));
                out.put("contribution12m", v.get("contribution_12m"));
                out.put("completedOrders", v.get("completed_orders"));
                out.put("rfm", Arrays.asList(v.get("r_score"), v.get("f_score"), v.get("m_score")));
                value.put("latestSnapshot", out);
                value.put("segments", db.queryForList("SELECT segment FROM segment_memberships WHERE run_id=? AND customer_id=? ORDER BY segment",
                        String.class, v.get("run_id"), canonicalId));
            }
            value.put("vipCriteriaMet", vipCriteriaMet(org, ids, Instant.now()));
            view.put("value", value);
        }
        view.put("issues", List.of());
        // 고객 누적 요약은 구현 단계 2(FR-220)에서 채운다
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("lastRun", null);
        summary.put("result", Map.of("state", "NONE"));
        view.put("summary", summary);
        view.put("syntheticData", syntheticData(org));
        return view;
    }

    /**
     * VIP 기준 충족(설계 v6 D40, DOMAIN 10-1). 등급(customers.tier)을 읽지도 바꾸지도 않는다.
     * 기준 고객과 별칭 묶음의 주문 중 asOf 전 12개월(주문 시각 기준):
     * 순결제액 = 취소 아닌 주문 금액 − 환불액(반품 환불은 refund_amount, 없으면 주문 금액; 결제 상태 REFUNDED는 주문 금액),
     * 완료 주문 = 취소 아님·배송 완료(DELIVERED)·환불 없음. 둘 중 하나가 조직 설정 값 이상이면 충족.
     */
    boolean vipCriteriaMet(long org, Long[] ids, Instant asOf) {
        Map<String, Object> row = db.queryForMap("""
                WITH o AS (
                  SELECT o.amount,
                         CASE WHEN r.refunded_at IS NOT NULL AND r.refunded_at <= ? THEN LEAST(o.amount, COALESCE(r.refund_amount, o.amount))
                              WHEN p.status = 'REFUNDED' THEN o.amount ELSE 0 END AS refunded,
                         f.status AS fulfillment
                  FROM orders o
                  LEFT JOIN order_returns r ON r.order_id=o.id AND r.organization_id=o.organization_id
                  LEFT JOIN payments p ON p.order_id=o.id AND p.organization_id=o.organization_id
                  LEFT JOIN fulfillments f ON f.order_id=o.id AND f.organization_id=o.organization_id
                  WHERE o.organization_id=? AND o.customer_id = ANY(?) AND o.status <> 'CANCELED'
                    AND o.ordered_at > ? AND o.ordered_at <= ?)
                SELECT COALESCE(sum(amount - refunded), 0) AS net,
                       count(*) FILTER (WHERE fulfillment='DELIVERED' AND refunded=0) AS completed,
                       (SELECT vip_min_net_payment_krw FROM organization_settings WHERE organization_id=?) AS min_net,
                       (SELECT vip_min_completed_orders FROM organization_settings WHERE organization_id=?) AS min_orders
                FROM o
                """, Timestamp.from(asOf), org, ids, Timestamp.from(asOf.atZone(ZoneOffset.UTC).minusMonths(12).toInstant()),
                Timestamp.from(asOf), org, org);
        if (row.get("min_net") == null) return false;
        return ((Number) row.get("net")).longValue() >= ((Number) row.get("min_net")).longValue()
                || ((Number) row.get("completed")).longValue() >= ((Number) row.get("min_orders")).longValue();
    }

    private String maskedCustomerName(long org, long customerId) {
        String name = db.queryForObject("SELECT name FROM customers WHERE organization_id=? AND id=?", String.class, org, customerId);
        String normalized = IdentityHasher.normalizeName(name);
        return normalized == null ? null : IdentityHasher.maskName(normalized);
    }

    public boolean syntheticData(long org) {
        List<Boolean> rows = db.queryForList("SELECT synthetic_world FROM organization_settings WHERE organization_id=?", Boolean.class, org);
        return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
    }

    // ── 원천 레코드와 식별 충돌 검토 (10.8.3) ──────────────────────────

    public Map<String, Object> identityRecords(long org, long actorId, String sourceSystem, String linkStatus, Integer page, Integer size) {
        Actor actor = member(org, actorId);
        if (!isAdminOrManager(actor) && actor.role() != Actor.Role.CX_MANAGER) throw forbidden("원천 레코드 목록은 팀장·CS/CX 관리자만 볼 수 있습니다.");
        int p = page(page);
        int s = size(size);
        List<Map<String, Object>> all = db.query("""
                SELECT r.id, r.source_system, r.source_customer_id, r.record_kind, l.customer_id, l.link_rule, l.review_group_id
                FROM source_customer_records r
                JOIN LATERAL (SELECT customer_id, link_rule, review_group_id FROM identity_links x WHERE x.organization_id=r.organization_id AND x.record_id=r.id ORDER BY x.id DESC LIMIT 1) l ON TRUE
                WHERE r.organization_id=? AND (CAST(? AS varchar) IS NULL OR r.source_system=CAST(? AS varchar))
                ORDER BY r.source_system, r.source_customer_id
                """, (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("recordId", rs.getLong(1));
            m.put("sourceSystem", rs.getString(2));
            m.put("sourceCustomerId", rs.getString(3));
            m.put("recordKind", rs.getString(4));
            String rule = rs.getString(6);
            m.put("customerId", "REVIEW_REQUIRED".equals(rule) ? rs.getLong(5) : canonical(org, rs.getLong(5)));
            m.put("linkRule", rule);
            m.put("linkStatus", "REVIEW_REQUIRED".equals(rule) ? "REVIEW_REQUIRED" : "LINKED");
            m.put("reviewGroupId", rs.getObject(7));
            return m;
        }, org, sourceSystem, sourceSystem);
        List<Map<String, Object>> filtered = all.stream()
                .filter(m -> linkStatus == null || linkStatus.isBlank() || linkStatus.equals(m.get("linkStatus"))).toList();
        return page(filtered.stream().skip((long) p * s).limit(s).toList(), filtered.size(), p, s);
    }

    public Map<String, Object> identityReviews(long org, long actorId, String status, Integer page, Integer size) {
        requireIdentityDecider(member(org, actorId));
        String wanted = status == null || status.isBlank() ? "PENDING" : status;
        if (!Set.of("PENDING", "DECIDED").contains(wanted)) throw badRequest("INVALID_STATUS", "status는 PENDING·DECIDED입니다.");
        int p = page(page);
        int s = size(size);
        List<Map<String, Object>> groups = new ArrayList<>();
        db.query("SELECT id, created_at FROM identity_review_groups WHERE organization_id=? ORDER BY created_at, id", rs -> {
            long groupId = rs.getLong(1);
            List<Map<String, Object>> records = reviewRecords(org, groupId);
            boolean pending = records.stream().anyMatch(r -> Boolean.TRUE.equals(r.get("pending")));
            records.forEach(r -> r.remove("pending"));
            if (pending == "PENDING".equals(wanted)) {
                Map<String, Object> group = new LinkedHashMap<>();
                group.put("reviewGroupId", groupId);
                group.put("createdAt", rs.getTimestamp(2).toInstant().toString());
                group.put("status", pending ? "PENDING" : "DECIDED");
                group.put("records", records);
                groups.add(group);
            }
        }, org);
        Map<String, Object> view = page(groups.stream().skip((long) p * s).limit(s).toList(), groups.size(), p, s);
        Long pendingRecords = db.queryForObject("""
                SELECT count(*) FROM source_customer_records r
                JOIN LATERAL (SELECT link_rule FROM identity_links x WHERE x.organization_id=r.organization_id AND x.record_id=r.id ORDER BY x.id DESC LIMIT 1) l ON TRUE
                WHERE r.organization_id=? AND l.link_rule='REVIEW_REQUIRED'
                """, Long.class, org);
        view.put("inputCount", pendingRecords);
        view.put("lastRun", lastIngestion(org));
        return view;
    }

    private List<Map<String, Object>> reviewRecords(long org, long groupId) {
        return db.query("""
                SELECT r.id, r.source_system, r.source_customer_id, r.record_kind, r.masked_name, r.masked_email, r.masked_phone,
                       first.id AS review_link_id, cur.link_rule
                FROM source_customer_records r
                JOIN LATERAL (SELECT id FROM identity_links x WHERE x.organization_id=r.organization_id AND x.record_id=r.id
                              AND x.link_rule='REVIEW_REQUIRED' AND x.review_group_id=? ORDER BY x.id LIMIT 1) first ON TRUE
                JOIN LATERAL (SELECT link_rule FROM identity_links x WHERE x.organization_id=r.organization_id AND x.record_id=r.id ORDER BY x.id DESC LIMIT 1) cur ON TRUE
                WHERE r.organization_id=? ORDER BY r.id
                """, (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("recordId", rs.getLong(1));
            m.put("sourceSystem", rs.getString(2));
            m.put("sourceCustomerId", rs.getString(3));
            m.put("recordKind", rs.getString(4));
            m.put("maskedName", rs.getString(5));
            m.put("maskedEmail", rs.getString(6));
            m.put("maskedPhone", rs.getString(7));
            long linkId = rs.getLong(8);
            Set<String> reasons = new TreeSet<>();
            List<Long> candidates = new ArrayList<>();
            db.query("SELECT candidate_customer_id, conflict_reasons FROM identity_link_candidates WHERE link_id=? ORDER BY candidate_customer_id", cr -> {
                candidates.add(canonical(org, cr.getLong(1)));
                for (Object reason : (Object[]) cr.getArray(2).getArray()) reasons.add(String.valueOf(reason));
            }, linkId);
            m.put("candidateCustomerIds", candidates.stream().distinct().toList());
            m.put("conflictReasons", reasons);
            m.put("pending", "REVIEW_REQUIRED".equals(rs.getString(9)));
            return m;
        }, groupId, org);
    }

    private Map<String, Object> lastIngestion(long org) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, status, received_at FROM cdp_ingestion_runs WHERE organization_id=? ORDER BY received_at DESC, id DESC LIMIT 1", org);
        if (rows.isEmpty()) return null;
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", rows.get(0).get("id"));
        run.put("status", "COMPLETED".equals(rows.get(0).get("status")) ? "SUCCEEDED" : "FAILED");
        run.put("finishedAt", ((Timestamp) rows.get(0).get("received_at")).toInstant().toString());
        return run;
    }

    public Map<String, Object> decide(long org, long actorId, long recordId, String decision, Long targetCustomerId, String reason) {
        requireIdentityDecider(member(org, actorId));
        if (!"SAME_CUSTOMER".equals(decision) && !"SEPARATE".equals(decision)) {
            throw badRequest("INVALID_DECISION", "decision은 SAME_CUSTOMER·SEPARATE입니다.");
        }
        if ("SAME_CUSTOMER".equals(decision) && targetCustomerId == null) {
            throw badRequest("TARGET_CUSTOMER_REQUIRED", "같은 고객 결정에는 targetCustomerId가 필요합니다.");
        }
        if (reason == null || reason.isBlank()) throw badRequest("REASON_REQUIRED", "결정 사유가 필요합니다.");
        return tx.execute(status -> {
            lockOrganization(org);
            List<Long> exists = db.queryForList("SELECT id FROM source_customer_records WHERE organization_id=? AND id=?", Long.class, org, recordId);
            if (exists.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "원천 레코드를 찾을 수 없습니다.");
            CurrentLink current = currentLink(org, recordId);
            if (!"REVIEW_REQUIRED".equals(current.rule())) {
                throw new ApiException(HttpStatus.CONFLICT, "IDENTITY_RECORD_NOT_PENDING", "검토 대기 레코드가 아닙니다.");
            }
            long tempProfile = current.customerId();
            long customerId;
            if ("SAME_CUSTOMER".equals(decision)) {
                long target = canonical(org, targetCustomerId);
                Set<Long> candidates = new TreeSet<>();
                for (long c : db.queryForList("SELECT candidate_customer_id FROM identity_link_candidates WHERE link_id=?", Long.class, current.linkId())) {
                    candidates.add(canonical(org, c));
                }
                if (!candidates.contains(target)) throw badRequest("TARGET_NOT_CANDIDATE", "후보 고객 중에서 골라야 합니다.");
                if (target == tempProfile) throw badRequest("TARGET_NOT_CANDIDATE", "자기 임시 프로필로는 이을 수 없습니다.");
                // 별칭은 한 단계로 유지한다: 임시 프로필을 가리키던 별칭도 새 기준 고객을 가리키게 행을 더한다(D11)
                for (long alias : aliasGroup(org, tempProfile)) {
                    if (alias == target) continue;
                    db.update("INSERT INTO customer_aliases(organization_id, alias_customer_id, canonical_customer_id, created_by, reason) VALUES (?,?,?,?,?)",
                            org, alias, target, actorId, reason.strip());
                }
                customerId = target;
            } else {
                customerId = tempProfile;
                // 별개로 결정된 식별자는 모호 식별자로 올려 이후 자동 연결에 쓰지 않는다(D10)
                db.query("SELECT email_hash, phone_hash FROM source_customer_records WHERE id=?", rs -> {
                    if (rs.getString(1) != null) addAmbiguous(org, "EMAIL", rs.getString(1), "SEPARATE 결정 레코드 " + recordId);
                    if (rs.getString(2) != null) addAmbiguous(org, "PHONE", rs.getString(2), "SEPARATE 결정 레코드 " + recordId);
                }, recordId);
            }
            long linkId = insertLink(org, recordId, customerId, "MANUAL", "MANUAL", current.reviewGroupId(), decision, actorId, reason.strip());
            Timestamp at = db.queryForObject("SELECT created_at FROM identity_links WHERE id=?", Timestamp.class, linkId);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("recordId", recordId);
            view.put("customerId", customerId);
            view.put("linkRule", "MANUAL");
            view.put("decidedBy", actorId);
            view.put("decidedAt", at.toInstant().toString());
            return view;
        });
    }

    /**
     * 서로 다른 검증 ID(같은 원천의 회원 레코드 둘 이상)가 같은 이메일·전화를 쓰면 그 식별자를 모호 식별자로 올려
     * 이후 자동 연결에 쓰지 않는다(설계 v6 D10). 이번 레코드의 연결은 이미 반대 근거로 정해졌다((c) 등).
     */
    private void markSharedByVerifiedIds(long org, String sourceSystem, String kind, String hash) {
        String column = kind.equals("EMAIL") ? "email_hash" : "phone_hash";
        String autoLink = kind.equals("EMAIL") ? "email_auto_link" : "phone_auto_link";
        Integer members = db.queryForObject("""
                SELECT count(DISTINCT source_customer_id) FROM source_customer_records
                WHERE organization_id=? AND source_system=? AND record_kind='MEMBER' AND %s=? AND %s
                """.formatted(column, autoLink), Integer.class, org, sourceSystem, hash);
        if (members != null && members >= 2) {
            addAmbiguous(org, kind, hash, "서로 다른 검증 ID " + members + "개가 같은 " + kind + " 사용(" + sourceSystem + ")");
        }
    }

    private void addAmbiguous(long org, String kind, String hash, String reason) {
        Integer exists = db.queryForObject("SELECT count(*) FROM identity_ambiguous_identifiers WHERE organization_id=? AND identifier_kind=? AND identifier_hash=?",
                Integer.class, org, kind, hash);
        if (exists == null || exists == 0) {
            db.update("INSERT INTO identity_ambiguous_identifiers(organization_id, identifier_kind, identifier_hash, reason) VALUES (?,?,?,?)",
                    org, kind, hash, reason);
        }
    }

    // ── 공통 ──────────────────────────────────────────────────────────

    /** 분석 입력을 쓰는 작업의 조직 단위 잠금(설계 v6 D8). */
    public void lockOrganization(long org) {
        db.queryForList("SELECT pg_advisory_xact_lock(?, ?)", Object.class, LOCK_NAMESPACE, (int) org);
    }

    private static List<JsonNode> sorted(JsonNode array, String key) {
        List<JsonNode> items = new ArrayList<>();
        if (array != null && array.isArray()) array.forEach(items::add);
        items.sort(Comparator.comparing(n -> n.path(key).asText("")));
        return items;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() || !value.isValueNode() ? null : value.asText();
    }

    private static Long longOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asLong();
    }

    private static Instant instant(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null) return null;
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException e) {
            try { return Instant.parse(value); } catch (DateTimeParseException ignored) { return null; }
        }
    }

    private static Timestamp ts(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Long[] longArray(List<Long> values) {
        return values.toArray(Long[]::new);
    }

    private static int page(Integer page) {
        return page == null || page < 0 ? 0 : page;
    }

    private static int size(Integer size) {
        return size == null || size <= 0 ? 50 : Math.min(size, 200);
    }

    private static Map<String, Object> page(List<?> items, long total, int page, int size) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("items", items);
        view.put("total", total);
        view.put("page", page);
        view.put("size", size);
        return view;
    }

    private JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String write(JsonNode value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", message);
    }

    private static ApiException badRequest(String code, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }
}
