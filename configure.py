"""Configure the upstream speaker backend for this Aura Grid deployment."""
from pathlib import Path

import yaml

config_path = Path("/zongzhu/data/.config.yaml")
config = yaml.safe_load(config_path.read_text())
config["selected_module"]["LLM"] = "AuraGrid"
config["LLM"]["AuraGrid"] = {
    "type": "aura",
    "origin": "http://10.0.0.7:8125",
    "token_file": "/zongzhu/private/aura-grid-token",
}
config["grok_bot"]["enabled"] = False
config["gateway"].update({"agent": "", "skills": []})
config["gateway"]["xiaoai"]["wake_words"] = ["你好米洛"]
config_path.write_text(yaml.safe_dump(config, allow_unicode=True, sort_keys=False))
