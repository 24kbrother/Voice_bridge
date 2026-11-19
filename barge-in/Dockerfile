FROM oh2p-aura-gateway:b91d7e2
RUN apt-get update \
    && apt-get install -y --no-install-recommends libspeexdsp1 \
    && rm -rf /var/lib/apt/lists/*
COPY barge.py server.py protocol.py /zongzhu-repo/xiaozhi-esp32-server/main/xiaozhi-server/core/gateway/xiaoai/
