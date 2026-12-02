# 悟空语音（Voice_bridge）完整可复现源码构建 Dockerfile
# 在 Voice_bridge 仓库根目录执行 ./deploy/build.sh 构建
FROM python:3.10-slim

# libopus0：音频 Opus 编解码；ffmpeg：合成语音转码
RUN apt-get update \
    && apt-get install -y --no-install-recommends libopus0 ffmpeg \
    && rm -rf /var/lib/apt/lists/*

ENV PYTHONIOENCODING=utf-8 \
    PYTHONUNBUFFERED=1 \
    TZ=Asia/Shanghai

# 安装 Python 依赖（版本由 upstream lock 文件锁定）
ARG PIP_INDEX_URL=https://mirrors.aliyun.com/pypi/simple/
COPY upstream/requirements-macos.txt upstream/requirements-macos.lock.txt /tmp/
RUN pip install --no-cache-dir --retries 5 -i "${PIP_INDEX_URL}" -r /tmp/requirements-macos.txt -c /tmp/requirements-macos.lock.txt \
    && rm -f /tmp/requirements-macos.txt /tmp/requirements-macos.lock.txt

# 1. 上游基线层（严格不改 upstream/ 快照）
WORKDIR /zongzhu-repo/xiaozhi-esp32-server/main/xiaozhi-server
COPY upstream/xiaozhi-esp32-server/main/xiaozhi-server/ ./
COPY upstream/firmware/ /zongzhu-repo/firmware/
COPY upstream/web/boards.json /zongzhu-repo/web/boards.json
COPY upstream/examples/grok-bot-webhook.example.json /zongzhu-repo/examples/
COPY deploy/.staging/backend.config.yaml /zongzhu-repo/examples/backend.config.yaml
COPY deploy/.staging/config.yaml /zongzhu-repo/xiaozhi-esp32-server/main/xiaozhi-server/config.yaml
COPY upstream/deploy/docker/zongzhu_docker.py /zongzhu-repo/deploy/docker/zongzhu_docker.py

# 音箱端 Client 与开机脚本（由 deploy/build.sh 从 AI_Speaker/aura_voice_bridge 暂存并校验 SHA-256）
COPY deploy/.staging/client /zongzhu-repo/oh2p-speaker/client/bin/client
COPY deploy/.staging/init.sh /zongzhu-repo/oh2p-speaker/client/init.sh
COPY deploy/.staging/snakers4_silero-vad /zongzhu-repo/xiaozhi-esp32-server/main/xiaozhi-server/models/snakers4_silero-vad
RUN chmod +x /zongzhu-repo/oh2p-speaker/client/bin/client && ln -s oh2p-speaker /zongzhu-repo/zongzhu-speaker

# 2. 悟空语音覆盖层（overlays + 入口脚本；barge.py 依赖 libspeexdsp1）
RUN apt-get update \
    && apt-get install -y --no-install-recommends libspeexdsp1 \
    && rm -rf /var/lib/apt/lists/*
COPY overlays/xiaozhi-server/ /zongzhu-repo/xiaozhi-esp32-server/main/xiaozhi-server/
COPY overlays/speaker-audio/ /opt/speaker-audio/
COPY deploy/voice_bridge.py /opt/voice-bridge-entrypoint.py

# 3. 挂载点软链接对齐 /data/voice-bridge
RUN rm -rf data models/sherpa-onnx-* \
    && mkdir -p models \
    && ln -s /data/voice-bridge/data data \
    && ln -s /data/voice-bridge/models/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03 \
             models/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03 \
    && ln -s /data/voice-bridge/models/sherpa-onnx-kws-open-xiaoai models/sherpa-onnx-kws-open-xiaoai

EXPOSE 4399 8000 8003 8443
ENTRYPOINT ["python3", "/opt/voice-bridge-entrypoint.py"]
CMD ["serve"]
