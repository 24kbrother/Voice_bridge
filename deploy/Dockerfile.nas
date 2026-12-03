ARG BASE_IMAGE=voice-bridge:v0.1.0-beta3
FROM ${BASE_IMAGE} AS gateway

FROM python:3.10-slim@sha256:6ff506466f8b1e981719b468cc0023b8ef000b983cdec0eafe119d01f379e31d
ARG MODEL_BASE_URL=https://auragrid.cn/download/voice-models
ARG PIP_INDEX_URL=https://mirrors.aliyun.com/pypi/simple/
ARG REVISION
LABEL org.opencontainers.image.revision="${REVISION}" \
      org.opencontainers.image.source="https://github.com/24kbrother/Voice_bridge"

ENV PYTHONIOENCODING=utf-8 \
    PYTHONUNBUFFERED=1 \
    TZ=Asia/Shanghai \
    VOICE_MODEL_DIR=/opt/voice-bridge-models

RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg libopus0 libspeexdsp1 \
    && rm -rf /var/lib/apt/lists/*
RUN --mount=type=bind,source=deploy/requirements-nas.txt,target=/tmp/requirements-nas.txt \
    --mount=type=bind,source=upstream/requirements-macos.lock.txt,target=/tmp/requirements.lock.txt \
    pip install --no-cache-dir --no-compile --retries 5 -i "$PIP_INDEX_URL" \
      -r /tmp/requirements-nas.txt -c /tmp/requirements.lock.txt \
    && pip check

COPY --from=gateway /zongzhu-repo/ /zongzhu-repo/
COPY --from=gateway /opt/speaker-audio/ /opt/speaker-audio/
COPY deploy/voice_bridge.py /opt/voice-bridge-entrypoint.py
WORKDIR /zongzhu-repo/xiaozhi-esp32-server/main/xiaozhi-server
RUN --mount=type=bind,source=nas-models,target=/model-input \
    mkdir -p "$VOICE_MODEL_DIR" \
    && cp -R /model-input/. "$VOICE_MODEL_DIR/" \
    && VOICE_MODEL_BASE_URL="$MODEL_BASE_URL" python3 /opt/voice-bridge-entrypoint.py download-models \
    && python3 /opt/voice-bridge-entrypoint.py check-models \
    && for model in "$VOICE_MODEL_DIR"/*; do ln -sfn "$model" "models/${model##*/}"; done

# Used by the board wake-response cache when the connection handlers are imported.
RUN --mount=type=bind,source=upstream/requirements-macos.lock.txt,target=/tmp/requirements.lock.txt \
    pip install --no-cache-dir --no-compile --retries 5 -i "$PIP_INDEX_URL" \
      -c /tmp/requirements.lock.txt portalocker \
    && pip check

EXPOSE 4399 8000 8003 8443
ENTRYPOINT ["python3", "/opt/voice-bridge-entrypoint.py"]
CMD ["nas-serve"]
