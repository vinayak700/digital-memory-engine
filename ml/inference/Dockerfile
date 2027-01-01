FROM python:3.11-slim

WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    RERANKER_MODEL=cross-encoder/ms-marco-MiniLM-L-6-v2 \
    NLI_MODEL=cross-encoder/nli-deberta-v3-small

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt \
    && useradd --create-home --shell /usr/sbin/nologin appuser

COPY app.py .
USER appuser

EXPOSE 8090
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8090", "--limit-concurrency", "16", "--timeout-keep-alive", "5"]
