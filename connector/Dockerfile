FROM python:3.13-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    FASTMCP_HOME=/data

WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY bitchord_connector ./bitchord_connector

RUN useradd --system --uid 10001 connector && mkdir -p /data && chown connector /data
USER connector
VOLUME /data

CMD ["python", "-m", "bitchord_connector"]
