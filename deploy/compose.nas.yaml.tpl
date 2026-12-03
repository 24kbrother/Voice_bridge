services:
  voice-bridge:
    image: voice-bridge-nas:__VERSION__
    pull_policy: never
    restart: unless-stopped
    environment:
      VOICE_HTTPS_PORT: "${VOICE_HTTPS_PORT:-19443}"
      VOICE_LAN_IP: "填写NAS的局域网IPv4"
    volumes:
      - ./state:/data/voice-bridge
    ports:
      - "4399:4399"
      - "${VOICE_HTTPS_PORT:-19443}:8443"
