ARG BASE_IMAGE
FROM ${BASE_IMAGE}
ARG MODEL_BASE_URL=https://auragrid.cn/download/voice-models
ARG REVISION
LABEL org.opencontainers.image.revision="${REVISION}" \
      org.opencontainers.image.source="https://github.com/24kbrother/Voice_bridge"

ENV VOICE_MODEL_DIR=/opt/voice-bridge-models
COPY deploy/voice_bridge.py /opt/voice-bridge-entrypoint.py
RUN --mount=type=bind,source=nas-models,target=/model-input \
    mkdir -p "$VOICE_MODEL_DIR" \
    && cp -R /model-input/. "$VOICE_MODEL_DIR/" \
    && VOICE_MODEL_BASE_URL="$MODEL_BASE_URL" python3 /opt/voice-bridge-entrypoint.py download-models \
    && python3 /opt/voice-bridge-entrypoint.py check-models \
    && for model in "$VOICE_MODEL_DIR"/*; do ln -sfn "$model" "models/${model##*/}"; done

CMD ["nas-serve"]
