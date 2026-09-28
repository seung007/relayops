# Council Round 1 Seal — 2026-08-27

Decision: choose a two-week solo AX/backend portfolio item from four candidates.

## Boyle — Empiricist

Position: Choose B, inventory/procurement exception back office with LLM summary/classification.

- A: ticket processing time, classification F1, response p95, retry success rate.
- B: exception detection precision/recall, invalid state-transition blocking, processing time, SQL p95. Avoid presenting rule-generated answers as LLM performance.
- C: citation correctness, answer correctness, correct abstention, retrieval p95. Avoid overlapping generated corpus and test set.
- D: anomaly precision/recall, alert latency, dashboard p95, recovery rate. Avoid conspicuous synthetic-only anomalies.
- B can use a fixed 80/20 held-out scenario set, 20 error analyses, before/after processing time, and p95.

## Hubble — Systems Thinker

Position: Choose B because it connects ERP/internal-system/SQL/REST/batch/LLM signals and leaves interview-defensible explanations for data integrity, idempotency, permissions/audit, and human review of LLM failures.

## Euclid — Adversary

Position: Do not label any option “AI-main SaaS.”

- A becomes a tutorial if it is a generic chatbot, fake tickets, and automatic answers.
- B becomes shallow if inventory is a fixed mock and LLM only classifies; do not claim ERP SaaS, forecasting, or auto-purchase.
- C becomes a RAG demo if it only has static documents, vector search, and citations.
- D becomes misleading without real cluster/GPU telemetry; do not claim Kubernetes/GPU operations.

## Plato — Pragmatist

Position: Choose B. The smallest viable build is product/inventory/purchase-order CRUD; automatic exception-ticket creation after a low-stock condition; state change; SQL dashboard; manager-facing LLM summary of today’s three exceptions. Use 50–100 fixed seed rows. Exclude login, external ERP integration, and realtime notification.

## Sagan — Steward + Product Lens

Position: Choose B. Without it, an operations team cannot bring order/inventory mismatch, delivery delay, and approval omission into one place and handle them by priority. The LLM should assist rather than decide.

## Anonymous Cross-Critique

- Boyle: UNCHANGED. AI-story and flashy demo must be sacrificed; a fixed 80/20 set may not represent real operational distribution.
- Hubble: UNCHANGED. Separate rules from LLM evaluation, but reduce feature scope to fund the evidence and failure cases.
- Euclid: UNCHANGED. Narrow B is viable, but removing authorization while showing approvals weakens the workflow credibility.
- Plato: UNCHANGED. Do one exception type first; combining shortage, delay, and approval exception expands the model too much.
- Sagan: UNCHANGED. Synthetic exceptions may not represent real frequency, loss, or workflow; do not claim otherwise.

Vote: 5/5 select B, provided it is described as a scoped operational back-office demonstration, not a production ERP or an AI-first autonomous SaaS.
