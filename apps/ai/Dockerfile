# RelayOps AI 분석 서버 이미지 (FastAPI). 기본은 규칙 기반(Local Baseline)이며 키 없이 동작한다.
FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy
WORKDIR /app
RUN pip install --no-cache-dir "uv==0.8.*"
COPY pyproject.toml uv.lock ./
RUN uv sync --frozen --no-dev --no-install-project
COPY app ./app
# 학습된 모델 묶음(ACTIVE·manifest·해시)을 이미지에 넣는다. 실행 사용자는 읽기만 하고, 로더가 해시가 다르면 규칙 판으로 돌아간다.
COPY models ./models
RUN groupadd --system app && useradd --system --gid app app && mkdir -p /data && chown app:app /data && chmod -R a-w /app/models
USER app
ENV PATH="/app/.venv/bin:$PATH" AI_PROVIDER=local RELAYOPS_POLICY_INDEX_PATH=/data/policy-index.db
EXPOSE 8000
# 접근 로그는 앱이 한 줄 JSON으로 남긴다(원래 주소·질의 문자열을 남기지 않게 uvicorn 기본 접근 로그는 끔)
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000", "--no-access-log"]
