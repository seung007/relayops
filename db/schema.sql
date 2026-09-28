PRAGMA foreign_keys = ON;
PRAGMA journal_mode = WAL;

CREATE TABLE IF NOT EXISTS organizations (
  id INTEGER PRIMARY KEY,
  name TEXT NOT NULL,
  slug TEXT NOT NULL UNIQUE,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS users (
  id INTEGER PRIMARY KEY,
  email TEXT NOT NULL UNIQUE,
  display_name TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS organization_members (
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  user_id INTEGER NOT NULL REFERENCES users(id),
  role TEXT NOT NULL CHECK (role IN ('ADMIN', 'MANAGER', 'AGENT')),
  PRIMARY KEY (organization_id, user_id)
);

CREATE TABLE IF NOT EXISTS customers (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  external_key TEXT NOT NULL,
  name TEXT NOT NULL,
  email TEXT,
  phone_masked TEXT,
  tier TEXT NOT NULL DEFAULT 'STANDARD' CHECK (tier IN ('STANDARD', 'VIP')),
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (organization_id, external_key)
);

CREATE TABLE IF NOT EXISTS products (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  sku TEXT NOT NULL,
  name TEXT NOT NULL,
  unit_price INTEGER NOT NULL CHECK (unit_price >= 0),
  active INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0, 1)),
  UNIQUE (organization_id, sku)
);

CREATE TABLE IF NOT EXISTS orders (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  customer_id INTEGER NOT NULL REFERENCES customers(id),
  order_number TEXT NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('PAYMENT_COMPLETED', 'PREPARING', 'SHIPPED', 'DELIVERED', 'CANCELED')),
  total_amount INTEGER NOT NULL CHECK (total_amount >= 0),
  ordered_at TEXT NOT NULL,
  updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (organization_id, order_number)
);

CREATE TABLE IF NOT EXISTS order_items (
  id INTEGER PRIMARY KEY,
  order_id INTEGER NOT NULL REFERENCES orders(id),
  product_id INTEGER NOT NULL REFERENCES products(id),
  quantity INTEGER NOT NULL CHECK (quantity > 0),
  unit_price INTEGER NOT NULL CHECK (unit_price >= 0),
  status TEXT NOT NULL CHECK (status IN ('ORDERED', 'PREPARING', 'SHIPPED', 'DELIVERED', 'CANCELED'))
);

CREATE TABLE IF NOT EXISTS payments (
  id INTEGER PRIMARY KEY,
  order_id INTEGER NOT NULL UNIQUE REFERENCES orders(id),
  provider TEXT NOT NULL,
  amount INTEGER NOT NULL CHECK (amount >= 0),
  status TEXT NOT NULL CHECK (status IN ('PAID', 'REFUND_PENDING', 'REFUNDED', 'FAILED')),
  transaction_ref TEXT NOT NULL UNIQUE,
  updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS fulfillments (
  id INTEGER PRIMARY KEY,
  order_id INTEGER NOT NULL UNIQUE REFERENCES orders(id),
  carrier TEXT,
  tracking_number TEXT,
  status TEXT NOT NULL CHECK (status IN ('UNFULFILLED', 'READY', 'SHIPPED', 'DELIVERED', 'CANCELED')),
  updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS conversations (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  customer_id INTEGER NOT NULL REFERENCES customers(id),
  related_conversation_id INTEGER REFERENCES conversations(id),
  assigned_user_id INTEGER REFERENCES users(id),
  subject TEXT NOT NULL,
  channel TEXT NOT NULL CHECK (channel IN ('WEB', 'KAKAO', 'NAVER')),
  priority TEXT NOT NULL DEFAULT 'NORMAL' CHECK (priority IN ('LOW', 'NORMAL', 'HIGH')),
  status TEXT NOT NULL CHECK (status IN ('IN_PROGRESS', 'SNOOZED', 'RESOLVED', 'CLOSED')),
  resolution_outcome TEXT CHECK (resolution_outcome IN ('CONFIRMED_RESOLVED', 'ASSUMED_RESOLVED', 'ABANDONED_NO_RESPONSE', 'ESCALATED', 'FAILED')),
  auto_reply_blocked INTEGER NOT NULL DEFAULT 0 CHECK (auto_reply_blocked IN (0, 1)),
  auto_reply_count INTEGER NOT NULL DEFAULT 0,
  opened_at TEXT NOT NULL,
  resolved_at TEXT,
  closed_at TEXT,
  updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS messages (
  id INTEGER PRIMARY KEY,
  conversation_id INTEGER NOT NULL REFERENCES conversations(id),
  sender_type TEXT NOT NULL CHECK (sender_type IN ('CUSTOMER', 'AGENT', 'SYSTEM')),
  sender_user_id INTEGER REFERENCES users(id),
  body TEXT NOT NULL,
  is_internal INTEGER NOT NULL DEFAULT 0 CHECK (is_internal IN (0, 1)),
  generated_by TEXT NOT NULL DEFAULT 'HUMAN' CHECK (generated_by IN ('HUMAN', 'AI')),
  ai_analysis_run_id INTEGER REFERENCES ai_analysis_runs(id),
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  edited_at TEXT,
  edited_by_user_id INTEGER REFERENCES users(id),
  deleted_at TEXT,
  deleted_by_user_id INTEGER REFERENCES users(id)
);

CREATE TABLE IF NOT EXISTS conversation_reads (
  conversation_id INTEGER NOT NULL REFERENCES conversations(id),
  user_id INTEGER NOT NULL REFERENCES users(id),
  last_read_message_id INTEGER REFERENCES messages(id),
  read_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (conversation_id, user_id)
);

CREATE TABLE IF NOT EXISTS conversation_status_history (
  id INTEGER PRIMARY KEY,
  conversation_id INTEGER NOT NULL REFERENCES conversations(id),
  from_status TEXT CHECK (from_status IN ('IN_PROGRESS', 'SNOOZED', 'RESOLVED', 'CLOSED')),
  to_status TEXT NOT NULL CHECK (to_status IN ('IN_PROGRESS', 'SNOOZED', 'RESOLVED', 'CLOSED')),
  actor_type TEXT NOT NULL CHECK (actor_type IN ('USER', 'SYSTEM', 'AI')),
  actor_id TEXT,
  reason TEXT,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS policy_documents (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  title TEXT NOT NULL,
  document_type TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS policy_versions (
  id INTEGER PRIMARY KEY,
  policy_document_id INTEGER NOT NULL REFERENCES policy_documents(id),
  version INTEGER NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('DRAFT', 'APPROVED', 'RETIRED')),
  effective_from TEXT NOT NULL,
  content TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (policy_document_id, version)
);

CREATE TABLE IF NOT EXISTS policy_chunks (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  policy_version_id INTEGER NOT NULL REFERENCES policy_versions(id),
  chunk_key TEXT NOT NULL,
  title TEXT NOT NULL,
  document_type TEXT NOT NULL,
  content TEXT NOT NULL,
  source_ref TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (policy_version_id, chunk_key)
);

CREATE VIRTUAL TABLE IF NOT EXISTS policy_chunks_fts USING fts5(
  chunk_id UNINDEXED,
  organization_id UNINDEXED,
  policy_version_id UNINDEXED,
  title,
  document_type,
  content,
  tokenize = 'unicode61'
);

CREATE TABLE IF NOT EXISTS task_definitions (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  key TEXT NOT NULL,
  name TEXT NOT NULL,
  UNIQUE (organization_id, key)
);

CREATE TABLE IF NOT EXISTS task_versions (
  id INTEGER PRIMARY KEY,
  task_definition_id INTEGER NOT NULL REFERENCES task_definitions(id),
  version INTEGER NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('DRAFT', 'PUBLISHED', 'RETIRED')),
  definition_json TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (task_definition_id, version)
);

CREATE TABLE IF NOT EXISTS task_runs (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  task_version_id INTEGER NOT NULL REFERENCES task_versions(id),
  conversation_id INTEGER NOT NULL REFERENCES conversations(id),
  ai_analysis_run_id INTEGER REFERENCES ai_analysis_runs(id),
  status TEXT NOT NULL CHECK (status IN ('CREATED', 'COLLECTING_INPUT', 'READY', 'EXECUTING', 'WAITING_APPROVAL', 'SUCCEEDED', 'FAILED', 'CANCELED')),
  idempotency_key TEXT NOT NULL UNIQUE,
  input_json TEXT NOT NULL,
  output_json TEXT,
  started_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  finished_at TEXT
);

CREATE TABLE IF NOT EXISTS ai_analysis_runs (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  conversation_id INTEGER NOT NULL REFERENCES conversations(id),
  provider TEXT NOT NULL,
  model TEXT NOT NULL,
  prompt_version TEXT NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED')),
  intent TEXT CHECK (intent IN ('ORDER_CANCELLATION', 'SHIPPING_STATUS', 'POLICY_QUESTION', 'OTHER')),
  confidence REAL CHECK (confidence IS NULL OR (confidence >= 0 AND confidence <= 1)),
  summary TEXT,
  risk_level TEXT CHECK (risk_level IS NULL OR risk_level IN ('LOW', 'MEDIUM', 'HIGH')),
  recommended_action TEXT CHECK (recommended_action IS NULL OR recommended_action IN (
    'REQUEST_CANCELLATION_APPROVAL', 'ANSWER_WITH_ORDER_STATUS', 'ANSWER_WITH_POLICY', 'ESCALATE'
  )),
  requires_approval INTEGER CHECK (requires_approval IS NULL OR requires_approval IN (0, 1)),
  input_message_ids_json TEXT NOT NULL,
  context_json TEXT NOT NULL,
  evidence_json TEXT,
  output_json TEXT,
  error_code TEXT,
  error_message TEXT,
  started_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  finished_at TEXT,
  duration_ms INTEGER
);

CREATE TABLE IF NOT EXISTS ax_workflow_runs (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  conversation_id INTEGER NOT NULL REFERENCES conversations(id),
  thread_id TEXT NOT NULL UNIQUE,
  status TEXT NOT NULL CHECK (status IN ('RUNNING', 'WAITING_APPROVAL', 'SUCCEEDED', 'REJECTED', 'ESCALATED', 'FAILED')),
  current_step TEXT NOT NULL,
  analysis_run_id INTEGER REFERENCES ai_analysis_runs(id),
  approval_id INTEGER REFERENCES approvals(id),
  error_code TEXT,
  error_message TEXT,
  started_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  finished_at TEXT,
  updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS cancellation_claims (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  order_id INTEGER NOT NULL REFERENCES orders(id),
  conversation_id INTEGER NOT NULL REFERENCES conversations(id),
  task_run_id INTEGER NOT NULL UNIQUE REFERENCES task_runs(id),
  policy_version_id INTEGER NOT NULL REFERENCES policy_versions(id),
  reason_code TEXT NOT NULL,
  reason_text TEXT,
  status TEXT NOT NULL CHECK (status IN ('REQUESTED', 'ACCEPTED', 'PROCESSING', 'COMPLETED', 'REJECTED', 'WITHDRAWN', 'FAILED')),
  requested_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  completed_at TEXT
);

CREATE TABLE IF NOT EXISTS cancellation_items (
  cancellation_claim_id INTEGER NOT NULL REFERENCES cancellation_claims(id),
  order_item_id INTEGER NOT NULL REFERENCES order_items(id),
  quantity INTEGER NOT NULL CHECK (quantity > 0),
  refund_amount INTEGER NOT NULL CHECK (refund_amount >= 0),
  PRIMARY KEY (cancellation_claim_id, order_item_id)
);

CREATE TABLE IF NOT EXISTS approvals (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  cancellation_claim_id INTEGER NOT NULL UNIQUE REFERENCES cancellation_claims(id),
  requested_by_user_id INTEGER NOT NULL REFERENCES users(id),
  decided_by_user_id INTEGER REFERENCES users(id),
  status TEXT NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED')),
  reason TEXT,
  requested_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  decided_at TEXT
);

CREATE TABLE IF NOT EXISTS tool_executions (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  task_run_id INTEGER NOT NULL REFERENCES task_runs(id),
  tool_name TEXT NOT NULL,
  operation_key TEXT NOT NULL,
  attempt INTEGER NOT NULL CHECK (attempt > 0),
  status TEXT NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'RETRYABLE_ERROR', 'PERMANENT_ERROR', 'OUTCOME_UNKNOWN')),
  request_json TEXT NOT NULL,
  response_json TEXT,
  error_code TEXT,
  error_message TEXT,
  started_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  finished_at TEXT,
  duration_ms INTEGER,
  UNIQUE (task_run_id, tool_name, attempt)
);

CREATE TABLE IF NOT EXISTS external_operations (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  provider TEXT NOT NULL,
  operation_key TEXT NOT NULL UNIQUE,
  operation_type TEXT NOT NULL,
  resource_ref TEXT NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('SUCCEEDED', 'FAILED')),
  result_json TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS audit_events (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  actor_type TEXT NOT NULL CHECK (actor_type IN ('CUSTOMER', 'USER', 'SYSTEM', 'AI')),
  actor_id TEXT,
  entity_type TEXT NOT NULL,
  entity_id TEXT NOT NULL,
  action TEXT NOT NULL,
  before_json TEXT,
  after_json TEXT,
  metadata_json TEXT,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS outbox_events (
  id INTEGER PRIMARY KEY,
  organization_id INTEGER NOT NULL REFERENCES organizations(id),
  aggregate_type TEXT NOT NULL,
  aggregate_id TEXT NOT NULL,
  event_type TEXT NOT NULL,
  payload_json TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED')),
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  published_at TEXT
);

CREATE INDEX IF NOT EXISTS idx_conversations_org_status ON conversations(organization_id, status, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_messages_conversation_time ON messages(conversation_id, created_at);
CREATE INDEX IF NOT EXISTS idx_conversation_reads_user ON conversation_reads(user_id, read_at DESC);
CREATE INDEX IF NOT EXISTS idx_conversation_status_history ON conversation_status_history(conversation_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_orders_customer_time ON orders(customer_id, ordered_at DESC);
CREATE INDEX IF NOT EXISTS idx_approvals_org_status ON approvals(organization_id, status, requested_at DESC);
CREATE INDEX IF NOT EXISTS idx_tool_executions_task ON tool_executions(task_run_id, started_at, id);
CREATE INDEX IF NOT EXISTS idx_ai_analysis_conversation ON ai_analysis_runs(conversation_id, started_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_ax_workflow_conversation ON ax_workflow_runs(conversation_id, started_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_ax_workflow_approval ON ax_workflow_runs(approval_id, status);
CREATE INDEX IF NOT EXISTS idx_external_operations_resource ON external_operations(organization_id, resource_ref, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_audit_entity ON audit_events(entity_type, entity_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_outbox_status ON outbox_events(status, created_at);
CREATE INDEX IF NOT EXISTS idx_policy_chunks_version ON policy_chunks(policy_version_id, chunk_key);
