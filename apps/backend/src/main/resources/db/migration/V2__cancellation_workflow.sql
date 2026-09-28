ALTER TABLE organization_settings ADD COLUMN approval_validity_hours INTEGER NOT NULL DEFAULT 24 CHECK (approval_validity_hours >= 1);
ALTER TABLE task_runs DROP CONSTRAINT task_runs_status_check;
UPDATE task_runs SET status = CASE status WHEN 'PENDING' THEN 'CREATED' WHEN 'RUNNING' THEN 'EXECUTING' ELSE status END;
ALTER TABLE task_runs ADD CONSTRAINT task_runs_status_check CHECK (status IN ('CREATED','WAITING_APPROVAL','EXECUTING','SUCCEEDED','FAILED','CANCELED'));
ALTER TABLE task_runs ADD CONSTRAINT uq_task_org UNIQUE(id, organization_id);
ALTER TABLE task_runs ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0);
ALTER TABLE task_runs ADD COLUMN max_attempts INTEGER NOT NULL DEFAULT 3 CHECK (max_attempts BETWEEN 1 AND 3);
ALTER TABLE task_runs ADD COLUMN error_code VARCHAR(60);
ALTER TABLE task_runs ADD COLUMN retryable BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE task_runs ADD COLUMN next_attempt_at TIMESTAMPTZ;
ALTER TABLE task_runs ADD COLUMN updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;

CREATE TABLE policy_documents (
    id BIGSERIAL PRIMARY KEY, organization_id BIGINT NOT NULL REFERENCES organizations(id),
    title VARCHAR(160) NOT NULL, UNIQUE(id, organization_id)
);
CREATE TABLE policy_versions (
    id BIGSERIAL PRIMARY KEY, organization_id BIGINT NOT NULL, policy_id BIGINT NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    status VARCHAR(20) NOT NULL CHECK (status IN ('DRAFT','APPROVED','RETIRED')),
    effective_from TIMESTAMPTZ NOT NULL, effective_until TIMESTAMPTZ,
    allows_cancellation BOOLEAN NOT NULL DEFAULT FALSE, body TEXT NOT NULL,
    UNIQUE(id, organization_id), UNIQUE(policy_id, version),
    FOREIGN KEY(policy_id, organization_id) REFERENCES policy_documents(id, organization_id),
    CHECK (effective_until IS NULL OR effective_until > effective_from)
);
CREATE TABLE orders (
    id BIGSERIAL PRIMARY KEY, organization_id BIGINT NOT NULL, customer_id BIGINT NOT NULL,
    order_number VARCHAR(80) NOT NULL, status VARCHAR(20) NOT NULL CHECK (status IN ('PAID','CANCELED')),
    amount BIGINT NOT NULL CHECK (amount > 0), updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(id, organization_id), UNIQUE(organization_id, order_number),
    FOREIGN KEY(customer_id, organization_id) REFERENCES customers(id, organization_id)
);
CREATE TABLE order_items (
    id BIGSERIAL PRIMARY KEY, organization_id BIGINT NOT NULL, order_id BIGINT NOT NULL,
    product_name VARCHAR(160) NOT NULL, quantity INTEGER NOT NULL CHECK (quantity > 0),
    unit_price BIGINT NOT NULL CHECK (unit_price >= 0),
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','CANCELED')),
    UNIQUE(id, organization_id), FOREIGN KEY(order_id, organization_id) REFERENCES orders(id, organization_id)
);
CREATE TABLE payments (
    order_id BIGINT PRIMARY KEY, organization_id BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('PAID','REFUNDED')),
    amount BIGINT NOT NULL CHECK (amount > 0), updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY(order_id, organization_id) REFERENCES orders(id, organization_id)
);
CREATE TABLE fulfillments (
    order_id BIGINT PRIMARY KEY, organization_id BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('READY','SHIPPED','DELIVERED','CANCELED')),
    tracking_number VARCHAR(100), updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY(order_id, organization_id) REFERENCES orders(id, organization_id)
);
CREATE TABLE cancellation_claims (
    id BIGSERIAL PRIMARY KEY, organization_id BIGINT NOT NULL, task_id BIGINT NOT NULL UNIQUE,
    order_id BIGINT NOT NULL, policy_version_id BIGINT NOT NULL,
    idempotency_key VARCHAR(120) NOT NULL, reason VARCHAR(300) NOT NULL,
    amount BIGINT NOT NULL CHECK (amount > 0), created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    released_at TIMESTAMPTZ,
    UNIQUE(id, organization_id), UNIQUE(organization_id, idempotency_key),
    FOREIGN KEY(task_id, organization_id) REFERENCES task_runs(id, organization_id),
    FOREIGN KEY(order_id, organization_id) REFERENCES orders(id, organization_id),
    FOREIGN KEY(policy_version_id, organization_id) REFERENCES policy_versions(id, organization_id)
);
CREATE TABLE cancellation_items (
    claim_id BIGINT NOT NULL, organization_id BIGINT NOT NULL, order_item_id BIGINT NOT NULL,
    quantity INTEGER NOT NULL CHECK(quantity > 0), unit_price BIGINT NOT NULL CHECK(unit_price >= 0),
    PRIMARY KEY(claim_id, order_item_id),
    FOREIGN KEY(claim_id, organization_id) REFERENCES cancellation_claims(id, organization_id),
    FOREIGN KEY(order_item_id, organization_id) REFERENCES order_items(id, organization_id)
);
CREATE UNIQUE INDEX uq_active_order_cancellation ON cancellation_claims(organization_id,order_id) WHERE released_at IS NULL;
ALTER TABLE approvals ADD COLUMN claim_id BIGINT UNIQUE;
ALTER TABLE approvals ADD COLUMN requested_by BIGINT;
ALTER TABLE approvals ADD COLUMN decided_by BIGINT;
ALTER TABLE approvals ADD COLUMN reason VARCHAR(300);
ALTER TABLE approvals ADD COLUMN expires_at TIMESTAMPTZ;
ALTER TABLE approvals ADD CONSTRAINT fk_approval_claim FOREIGN KEY(claim_id, organization_id) REFERENCES cancellation_claims(id, organization_id);
ALTER TABLE approvals ADD CONSTRAINT fk_approval_requester FOREIGN KEY(organization_id, requested_by) REFERENCES organization_members(organization_id, user_id);
ALTER TABLE approvals ADD CONSTRAINT fk_approval_decider FOREIGN KEY(organization_id, decided_by) REFERENCES organization_members(organization_id, user_id);
ALTER TABLE approvals ADD CONSTRAINT chk_claim_expiry CHECK(claim_id IS NULL OR expires_at IS NOT NULL);

CREATE TABLE tool_executions (
    id BIGSERIAL PRIMARY KEY, organization_id BIGINT NOT NULL, task_id BIGINT NOT NULL,
    operation VARCHAR(40) NOT NULL, attempt INTEGER NOT NULL,
    outcome VARCHAR(30) NOT NULL, error_code VARCHAR(60), duration_ms BIGINT NOT NULL,
    idempotency_key VARCHAR(120) NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY(task_id, organization_id) REFERENCES task_runs(id, organization_id)
);
-- Independent Mock provider state: no FK to CRM rows, so an external commit survives CRM rollback.
CREATE TABLE mock_commerce_orders (
    organization_id BIGINT NOT NULL, order_id BIGINT NOT NULL, amount BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'READY',
    fault_mode VARCHAR(30) NOT NULL DEFAULT 'NONE' CHECK(fault_mode IN ('NONE','RETRY_ONCE','RETRY_ALWAYS','PERMANENT','RESPONSE_LOST')),
    calls INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(organization_id, order_id)
);
CREATE TABLE mock_cancellation_results (
    organization_id BIGINT NOT NULL, idempotency_key VARCHAR(120) NOT NULL,
    order_id BIGINT NOT NULL, amount BIGINT NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(organization_id, idempotency_key), UNIQUE(organization_id, order_id)
);

CREATE FUNCTION enforce_task_transition() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.status = NEW.status THEN RETURN NEW; END IF;
    IF NOT (
        (OLD.status = 'CREATED' AND NEW.status IN ('WAITING_APPROVAL','CANCELED')) OR
        (OLD.status = 'WAITING_APPROVAL' AND NEW.status IN ('EXECUTING','CANCELED','FAILED')) OR
        (OLD.status = 'EXECUTING' AND NEW.status IN ('SUCCEEDED','FAILED')) OR
        (OLD.status = 'FAILED' AND NEW.status = 'EXECUTING')
    ) THEN RAISE EXCEPTION 'INVALID_TASK_TRANSITION'; END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_task_transition BEFORE UPDATE OF status ON task_runs FOR EACH ROW EXECUTE FUNCTION enforce_task_transition();

CREATE FUNCTION protect_claim_snapshot() RETURNS TRIGGER AS $$
BEGIN
    IF TG_TABLE_NAME='cancellation_claims' AND TG_OP='UPDATE' THEN
        IF (to_jsonb(OLD)-'released_at')=(to_jsonb(NEW)-'released_at') AND OLD.released_at IS NULL AND NEW.released_at IS NOT NULL
           AND EXISTS(SELECT 1 FROM approvals WHERE claim_id=OLD.id AND status IN ('REJECTED','EXPIRED')) THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'CANCELLATION_SNAPSHOT_IMMUTABLE';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_claim_snapshot BEFORE UPDATE OR DELETE ON cancellation_claims FOR EACH ROW EXECUTE FUNCTION protect_claim_snapshot();
CREATE TRIGGER trg_claim_item_snapshot BEFORE UPDATE OR DELETE ON cancellation_items FOR EACH ROW EXECUTE FUNCTION protect_claim_snapshot();

CREATE FUNCTION enforce_approval_transition() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.status <> NEW.status AND NOT (
        (OLD.status='PENDING' AND NEW.status IN ('APPROVED','REJECTED','EXPIRED')) OR
        (OLD.status='APPROVED' AND NEW.status='EXPIRED')
    ) THEN RAISE EXCEPTION 'INVALID_APPROVAL_TRANSITION'; END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_approval_transition BEFORE UPDATE OF status ON approvals FOR EACH ROW EXECUTE FUNCTION enforce_approval_transition();

INSERT INTO policy_documents(organization_id,title) VALUES(1,'Demo cancellation policy');
INSERT INTO policy_versions(organization_id,policy_id,version,status,effective_from,allows_cancellation,body)
SELECT 1,id,1,'APPROVED','2026-01-01T00:00:00Z',TRUE,'Paid, unshipped orders require manager approval for full cancellation.' FROM policy_documents WHERE organization_id=1;
INSERT INTO orders(organization_id,customer_id,order_number,status,amount) VALUES(1,1,'DEMO-ORDER-1001','PAID',50000);
INSERT INTO order_items(organization_id,order_id,product_name,quantity,unit_price) SELECT 1,id,'Demo bag',1,50000 FROM orders WHERE order_number='DEMO-ORDER-1001';
INSERT INTO payments(organization_id,order_id,status,amount) SELECT 1,id,'PAID',amount FROM orders WHERE order_number='DEMO-ORDER-1001';
INSERT INTO fulfillments(organization_id,order_id,status) SELECT 1,id,'READY' FROM orders WHERE order_number='DEMO-ORDER-1001';
INSERT INTO mock_commerce_orders(organization_id,order_id,amount) SELECT organization_id,id,amount FROM orders;
