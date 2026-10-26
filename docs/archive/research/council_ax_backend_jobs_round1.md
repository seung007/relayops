> **보관 · 대체됨(2026-10-22).** 문의 처리 중심이던 옛 전제의 기록이에요. 지금 기준이 아니에요. 고객 관계 CRM 정의와 2026-10-20~22 결정(D12~D24)으로 대체됨. 현행 기준: `docs/DOMAIN.md`, `research/relayops-expansion/자료실/01_결정사항.md`.

# Council Round 1 - AX/Backend Job Posting Analysis

Date: 2026-08-27

Context: 비전공, 개발 학습 5~6개월, KDT AI 풀스택 과정 수강생의 파이널 프로젝트/포트폴리오 방향 판단.

## Empiricist

반복 신호는 백엔드/API/SQL/운영이다. 인티그레이션은 Node.js/TypeScript, LLM API 게이트웨이, RAG, 함수호출, PostgreSQL, 보안을 요구한다. 데이시스는 Python/SQL, AI 파이프라인, Docker/Kubernetes, 설계-구현-운영을 본다. F&F는 Spring Boot REST API, RDBMS SQL, 배치/자동화, React TS, LLM API를 본다. 따라서 측정 가능한 AX 백엔드 프로젝트가 가장 강하다.

## Systems Thinker

6개월 뒤 효과가 큰 방향은 업무 문제, 데이터/API, LLM/RAG/Agent, 운영 가능한 백엔드가 연결된 프로젝트다. PM/PO 단독 포트폴리오보다 백엔드/FDE형 프로젝트 안에 PRD와 업무흐름 분석을 포함하는 쪽이 개발 직무와 기획 직무 양쪽 신호를 남긴다.

## Adversary

LLM/RAG 백엔드 프로젝트를 정답으로 미는 것은 위험하다. 공고들이 요구하는 것은 단순 RAG 데모가 아니라 운영 백엔드, 고객 문제정의, 문서화, 데이터/SQL, 보안, 배치, 배포까지 묶인 실무형 AX다. 더 강한 방향은 AI가 붙은 업무 시스템이며, LLM 기능은 분류, 요약, 추천 등으로 제한하는 편이 기본기 증명에 유리하다.

## Pragmatist

범위는 LLM API 게이트웨이, 작은 RAG, 업무 자동화 대시보드까지로 줄이는 것이 좋다. 우선순위는 API 게이트웨이, PostgreSQL 기반 CRUD/검색, RAG 질의응답, React 관리 화면이다. Kubernetes, 대규모 배치, ERP, 이미지/비디오 생성 AI, 복잡한 에이전트 워크플로우는 실패면이 크다.

## Dev Lens

인티그레이션 AX 백엔드형 프로젝트가 가장 덜 망가지고, F&F ERP/AI 백엔드가 그다음이다. 최소 아키텍처는 React UI, NestJS 또는 Express TypeScript API, PostgreSQL, Redis 캐시, LLM adapter, RAG worker, auth/rate limit, eval/log 테이블이다. 깨지는 지점은 LLM 비결정성, 툴 호출 실패, 응답 지연, 벡터 검색 품질, 비용, DB 마이그레이션이다.
