# RelayOps AI 분석 서버 이미지 (FastAPI). 기본은 규칙 기반(Local Baseline)이며 키 없이 동작한다.
FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy
WORKDIR /app
RUN pip install --no-cache-dir "uv==0.8.*"
COPY pyproject.toml uv.lock ./
RUN uv sync --frozen --no-dev --no-install-project
COPY app ./app
RUN groupadd --system app && useradd --system --gid app app && mkdir -p /data && chown app:app /data
USER app
ENV PATH="/app/.venv/bin:$PATH" AI_PROVIDER=local RELAYOPS_POLICY_INDEX_PATH=/data/policy-index.db
EXPOSE 8000
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000"]
