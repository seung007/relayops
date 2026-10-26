> **보관 · 대체됨(2026-10-22).** 문의 처리 중심이던 옛 전제의 기록이에요. 지금 기준이 아니에요. 고객 관계 CRM 정의와 2026-10-20~22 결정(D12~D24)으로 대체됨. 현행 기준: `docs/DOMAIN.md`, `research/relayops-expansion/자료실/01_결정사항.md`.

# Council Round 1 v2 - AX/Backend Portfolio Direction

Date: 2026-08-27

Context: 비전공, 개발 학습 5~6개월, KDT AI 풀스택 과정 수강생의 파이널 프로젝트/포트폴리오 방향 재분석. Applied skills: council, grounded, prime-agent, system-prompt-architect.

## Grounded / Empiricist

제공 공고 근거는 AI를 붙인 백엔드/AX 업무형 포트폴리오를 지지하지만, 특정 스택 하나나 합격 공식까지는 지지하지 않는다. 반복 신호는 LLM/RAG/Agent/API 자동화와 백엔드 기본기다. 미확인 공백은 실제 합격자 수준, 과제 난이도, 기업별 가중치, KDT 수료자 우대의 실효성이다.

## Prime Agent Lens

가장 강한 포트폴리오 방향은 거창한 자율 에이전트가 아니라, 관측 가능하고 재시도 가능한 에이전트형 백엔드 업무 자동화 시스템이다. Prime Agent의 설계 신호는 요청 접수와 결과 완료를 분리하는 job handle 구조, 상태/결과 전달, 목표 상태, heartbeat, 실패 후 refine, 회귀 테스트 harness다. 임의 코드 실행형 에이전트는 보안 리스크가 크다.

## System Prompt Architect Lens

포트폴리오는 AI 앱을 만들었다가 아니라 운영 가능한 LLM 업무 시스템을 설계했다를 보여줘야 한다. 시스템 프롬프트 산출물은 Identity/environment, Knowledge/uncertainty, Tone, Safety, Tools, Retrieval, Output, Precedence 순서의 운영 지침 목차, 주입값 목록, citation format, 문서/웹 결과를 지시가 아닌 데이터로 취급하는 규칙을 포함해야 한다.

## Adversary

AI 업무 자동화 백엔드 시스템은 그럴듯하지만 과밀하고 차별화가 약할 수 있다. RAG, 함수호출, LLM API를 전면에 세우면 튜토리얼 조립처럼 보일 위험이 있다. 더 강한 방향은 ERP/운영/데이터 백엔드가 본체이고, LLM은 예외 처리 요약이나 쿼리 보조로 제한하는 것이다.

## Pragmatist / Steward

지금은 AI Agent/RAG 풀스택보다 Spring/SQL/자동화, 얇은 LLM API, 운영 흔적 포트폴리오가 가장 방어 가능하다. 미래의 지원자는 왜 이 구조였는지, 장애 나면 어떻게 보는지, SQL을 왜 그렇게 짰는지 면접에서 설명해야 한다. Agent 자율성, RAG 품질평가, 보안을 얕게 붙이면 방어 비용이 미래 지원자에게 전가된다.
