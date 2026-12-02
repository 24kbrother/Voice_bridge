services:
  voice-bridge:
    image: ${VOICE_BRIDGE_IMAGE:?Set VOICE_BRIDGE_IMAGE}
    container_name: voice-bridge
    restart: unless-stopped
    environment:
      TZ: Asia/Shanghai
      VOICE_GATEWAY_TLS_CERT: /run/tls/server.crt
      VOICE_GATEWAY_TLS_KEY: /run/tls/server.key
      VOICE_AG_CA_FILE: ${VOICE_AG_CA_FILE:-}
      VOICE_MODEL_BASE_URL: ${VOICE_MODEL_BASE_URL:-}
    volumes:
      - ./state:/data/voice-bridge
      - ${VOICE_TLS_DIR:?Set VOICE_TLS_DIR}:/run/tls:ro
    ports:
      - "${VOICE_LAN_IP:?Set VOICE_LAN_IP}:4399:4399"
      - "${VOICE_LAN_IP:?Set VOICE_LAN_IP}:${VOICE_HTTPS_PORT:-19443}:8443"
    networks:
      - pro

networks:
  pro:
    external: true
    name: ${VOICE_PRO_NETWORK:-aura-grid-pro_aura-pro-internal}
