> **보관 · 대체됨(2026-10-22).** 문의 처리 중심이던 옛 전제의 기록이에요. 지금 기준이 아니에요. 고객 관계 CRM 정의와 2026-10-20~22 결정(D12~D24)으로 대체됨. 현행 기준: `docs/DOMAIN.md`, `research/relayops-expansion/자료실/01_결정사항.md`.

# AX Solution Selection Council - Sealed Round 1

Date: 2026-08-28

Decision context: A non-CS KDT learner with 5-6 months of development experience has at most two weeks to clone a publicly documented company solution, build the SaaS/RDB core first, then add RAG/Agent evaluation and Hooks automation.

## Product Lens

- Position: ChannelTalk/ALF ranks first.
- Ranking: ChannelTalk, AgileSoda, Laight AI, Integration, AgentBlue.
- Reason: ALF publicly documents rules, knowledge, tasks, deployment, conversations, and statistics. A single order-cancellation workflow preserves user value and measurable operations.
- Fatal risk: Reducing it to a Q&A chatbot removes task execution and measurement.
- Confidence: medium.

## Dev Lens

- Position: A narrow ChannelTalk/ALF order-cancellation task ranks first.
- Ranking: ChannelTalk, Integration, AgileSoda, AgentBlue, Laight AI.
- Reason: Trigger, data collection, function call, approval, branching, completion, test/live environments, logs, and metrics map cleanly to normalized RDB entities and integration tests.
- Fatal risk: Missing idempotency, state-transition history, and retry boundaries around order cancellation.
- Confidence: medium.

## Systems Thinker

- Position: ChannelTalk/ALF ranks first for transferability across AX backend roles.
- Ranking: ChannelTalk, Integration, AgileSoda, AgentBlue, Laight AI.
- Reason: The same repository can demonstrate CRUD/API/RDB, RAG, tool calling, evaluation, webhooks, and observability.
- Fatal risk: Building messaging, multitenancy, search, and agents at once creates compounding technical debt.
- Confidence: medium.

## Pragmatist

- Position: A narrow ChannelTalk/ALF shipping inquiry and return-request clone is the cheapest complete proof.
- Ranking: ChannelTalk, Integration, AgileSoda, AgentBlue, Laight AI.
- Reason: Public product boundaries support a 48-hour SaaS skeleton and a two-week measured AX extension.
- Fatal risk: A generic RAG chatbot would not prove task execution.
- Confidence: medium.

## Adversary

- Position: AgentBlue ranks first; ChannelTalk risks becoming a familiar AI demo instead of strong enterprise backend evidence.
- Ranking: AgentBlue, Integration, AgileSoda, ChannelTalk, Laight AI.
- Reason: AgentBlue explicitly includes meta schemas, ontology, API Hub, workflow, RBAC/governance, usage history, error rate, token cost, and test tooling. A single purchasing approval workflow can preserve that architecture.
- Fatal risk: Without SAP and business-process understanding, it becomes an ERP-looking dashboard.
- Confidence: high.

## Sealed Vote

- ChannelTalk/ALF: 4
- Blueward/AgentBlue: 1
- Unresolved disagreement: public workflow clarity and two-week feasibility versus stronger ERP/enterprise architecture evidence.
