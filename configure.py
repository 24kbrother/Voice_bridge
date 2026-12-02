"""Configure the upstream speaker backend for this Aura Grid deployment."""
import os
from pathlib import Path

import yaml

config_path = Path("/data/voice-bridge/data/.config.yaml")
config = yaml.safe_load(config_path.read_text())
config["selected_module"]["LLM"] = "AuraGrid"
config["LLM"]["AuraGrid"] = {
    "type": "aura",
    "origin": "http://10.0.0.7:8125",
    "token_file": "/data/voice-bridge/private/aura-grid-token",
}
config["grok_bot"]["enabled"] = False
config["gateway"].update({"agent": "", "skills": []})
speaker = config["gateway"]["xiaoai"]
gateway_id, speaker_id = os.environ.get("OH2P_GATEWAY_ID"), os.environ.get("OH2P_SPEAKER_ID")
if bool(gateway_id) != bool(speaker_id):
    raise SystemExit("OH2P_GATEWAY_ID 与 OH2P_SPEAKER_ID 必须一起设置。")
if gateway_id and speaker_id:
    speaker.update(gateway_id=gateway_id, speaker_id=speaker_id)
config_path.write_text(yaml.safe_dump(config, allow_unicode=True, sort_keys=False))
