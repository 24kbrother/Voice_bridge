"""GET /gateway (the page) and GET /gateway/api/status (JSON).

G8b: GET /gateway/assets/<file> (the board downloads its new assets image) and
POST /gateway/api/wake_word (change a board's wake word; this Mac, or the page's token).
G18b: POST /gateway/api/login (password -> token) and POST /gateway/api/control (board
settings, reboot, Wi-Fi set-up, music); changes need the token only when gateway.password is set (core/gateway/control.py).
"""
import asyncio
from pathlib import Path

from aiohttp import web

from core.gateway import admin_password, board_tools, control, firmware, flow, modules, settings, status, tasks, voice_pairing, wake_assets
from core.gateway.xiaoai import control as speaker_control, flash_job as speaker_flash, setup as speaker_setup

PAGE = Path(__file__).with_name("page.html")
NO_STORE = {"Cache-Control": "no-store"}
LOCAL = {"127.0.0.1", "::1"}
MAX_ASSETS = 8 * 1024 * 1024  # the assets partition


def _board_id(device):
    """Full device_id matching `device` or ending with it; error text otherwise."""
    device = (device or "").strip().lower()
    known = {k for k in status._boards if k} | {
        c.device_id for c in list(status._conns.values()) if getattr(c, "device_id", None)
    }
    matches = [k for k in known if device and k.lower().endswith(device)]
    if len(matches) > 1:
        return None, "有好几块板子对得上，请写完整的板子编号"
    if not matches:
        return None, "找不到这块板子"
    return matches[0], None


def _board_conn(device):
    """The live connection of the board whose id is `device` or ends with it; error text otherwise."""
    device = (device or "").strip().lower()
    conns = [c for c in list(status._conns.values())
             if c.device_id and device and c.device_id.lower().endswith(device)]
    if len({c.device_id for c in conns}) > 1:
        return None, "有好几块板子对得上，请写完整的板子编号"
    if not conns:
        return None, "板子没连着：先喊唤醒词把它叫醒，再马上运行"
    return conns[-1], None


class GatewayPageHandler:
    def __init__(self, config: dict):
        self.config = config

    async def handle_page(self, request):
        return web.Response(text=PAGE.read_text(encoding="utf-8"), content_type="text/html", headers=NO_STORE)

    async def handle_status(self, request):
        music = await asyncio.to_thread(control.music_status)
        checked = await asyncio.to_thread(modules.cached, self.config)
        handed = await asyncio.to_thread(tasks.cached, self.config, status.names())
        snapshot = status.snapshot(self.config)
        for board in snapshot["boards"]:
            if not board.get("bridge"):
                full_id, _ = _board_id(board.get("id"))
                board["subtitle_mode"] = settings.board_subtitle_mode(full_id)
                raw = status._boards.get(full_id, {}) if full_id else {}
                raw_words = raw.get("wake_words")
                if isinstance(raw_words, list) and raw_words:
                    words = [str(w).strip() for w in raw_words if str(w).strip()]
                else:
                    fallback = str(raw.get("reported_wake") or board.get("wake") or "").strip()
                    words = [w.strip() for w in fallback.split("、") if w.strip()] if fallback else []
                raw_pending = raw.get("wake_words_new")
                pending = [str(w).strip() for w in raw_pending if str(w).strip()] if isinstance(raw_pending, list) else []
                tools_list = (board.get("info") or {}).get("tools") or []
                has_hot_wake = any((t.get("name") if isinstance(t, dict) else t) == "self.wake_words.set" for t in tools_list)
                if has_hot_wake:
                    board["wake_hot_reload"] = True
                    if not words and board.get("online") and full_id:
                        conn, _ = _board_conn(full_id)
                        if conn is not None:
                            try:
                                res = await board_tools.call_board_tool(conn, "self.wake_words.get", {}, timeout=2)
                                data = board_tools.tool_json(res)
                                if isinstance(data, dict) and isinstance(data.get("words"), list):
                                    fetched = [str(w).strip() for w in data["words"] if str(w).strip()]
                                    if fetched:
                                        words = fetched
                                        raw_rec = status._boards.setdefault(full_id, {})
                                        raw_rec["wake_words"] = list(fetched)
                                        raw_rec["reported_wake"] = fetched[0]
                                        status._save()
                            except RuntimeError:
                                pass
                board["wake_words"] = words
                board["wake_words_pending"] = pending
                if board.get("wake_pending") and pending:
                    board["wake"] = "、".join(pending)
                elif words and not board.get("wake_pending"):
                    board["wake"] = "、".join(words)
            if board["type"] == "esp-box-3":
                _, reason = wake_assets.package_assets(
                    wake_assets.firmware_root(self.config), board["type"], board["version"], board["variant"]
                )
                board["wake_edit_error"] = reason
        return web.json_response(snapshot | {"music": music,
                                 "password": control.password_required(self.config),
                                 "password_setup": admin_password.setup_available(admin_password.record()),
                                 "password_setup_required": control.requires_password_setup(self.config),
                                 "password_managed": bool(admin_password.record().get("verifier")),
                                 "settings": control.settings_view(self.config), "modules": checked,
                                 "tasks": handed, "flow": flow.view(self.config),
                                 "firmware": await asyncio.to_thread(firmware.listing),
                                 "speaker_setup": await asyncio.to_thread(speaker_setup.view, self.config),
                                 "speaker_flash": await asyncio.to_thread(speaker_flash.view)},
                                 headers=NO_STORE)

    def _token_ok(self, request):
        if admin_password.record().get("verifier") and not request.secure:
            return False
        return control.allowed(self.config, request.headers.get("X-Gateway-Token", ""))

    def _ag_devices(self):
        devices = {}
        for device_id in voice_pairing.device_ids():
            board = status._boards.get(device_id, {})
            devices[device_id] = {"id": device_id, "label": board.get("name") or board.get("type") or "语音设备",
                                  "online": False}
        live_boards = {conn.device_id for conn in status._conns.values()}
        for device_id, client_id in voice_pairing.seen_boards().items():
            board = status._boards.get(device_id, {})
            if not status.is_bridge(device_id):
                devices[device_id] = {"id": device_id, "label": board.get("name") or board.get("type") or "ESP32",
                                      "online": device_id in live_boards, "clientId": client_id}
        for device_id in speaker_control.speakers:
            devices[device_id] = {"id": device_id, "label": "小爱音箱", "online": True}
        return devices

    async def handle_ag_pairing(self, request):
        def reply(data, status=200):
            return web.json_response(data, status=status, headers=NO_STORE)

        if not request.secure:
            return reply({"error": "请使用 HTTPS 打开网关管理页。"}, 403)
        if not control.password_required(self.config) or not self._token_ok(request):
            return reply({"error": "请启用管理口令并登录。"}, 401)
        try:
            body = await request.json()
            if not isinstance(body, dict):
                raise ValueError
        except ValueError:
            return reply({"error": "请求格式不对。"}, 400)

        try:
            action = body.get("action")
            if action == "probe-cert":
                cert_info = await asyncio.to_thread(voice_pairing.probe_cert, body.get("origin"))
                return reply(cert_info)
            if action == "trust-cert":
                trusted_info = await asyncio.to_thread(voice_pairing.trust_cert, body.get("origin"), body.get("fingerprint"))
                return reply(trusted_info)
            devices = self._ag_devices()
            device_id = body.get("device")
            if action in ("pair", "verify", "unlink") and (
                not isinstance(device_id, str) or device_id not in devices
            ):
                return reply({"error": "请选择要管理的语音设备。"}, 409)
            if action == "pair":
                selected = (self.config.get("selected_module") or {}).get("LLM")
                llm = (self.config.get("LLM") or {}).get(selected) or {}
                if llm.get("type") != "aura":
                    return reply({"error": "请先为网关启用 Aura Grid Pro 对话模块。"}, 409)
                target = devices[device_id]
                if not target["online"] and not target.get("clientId"):
                    return reply({"error": "请先唤醒要配对的设备，再提交配对码。"}, 409)
                await asyncio.to_thread(voice_pairing.pair, body.get("origin"), body.get("code"), device_id,
                                        client_id=target.get("clientId"))
            elif action == "verify":
                await asyncio.to_thread(voice_pairing.verify, device_id)
            elif action == "unlink":
                await asyncio.to_thread(voice_pairing.unlink, device_id)
            elif action != "status":
                return reply({"error": "未知操作。"}, 400)
        except (voice_pairing.PairingError, PermissionError) as error:
            return reply({"error": str(error)}, 409)
        except OSError:
            return reply({"error": "无法读取或保存授权配置。"}, 500)
        return reply({"devices": [
            {key: device[key] for key in ("id", "label", "online")}
            | {"pairable": device["online"] or bool(device.get("clientId"))}
            | voice_pairing.status(device["id"])
            for device in self._ag_devices().values()
        ]})

    async def handle_login(self, request):
        if admin_password.record().get("verifier") and not request.secure:
            return web.json_response({"error": "请通过 HTTPS 登录管理页。"}, status=403, headers=NO_STORE)
        if not control.password_required(self.config):
            return web.json_response({"token": ""})  # no password set: everything is open
        try:
            password = str((await request.json()).get("password", ""))
        except ValueError:
            password = ""
        token = await asyncio.to_thread(control.login, self.config, password)
        if token is None:
            await asyncio.sleep(1)  # slow down guessing
            return web.json_response({"error": "口令不对"}, status=403)
        return web.json_response({"token": token}, headers=NO_STORE)

    async def handle_admin_password(self, request):
        def reply(data, status=200):
            return web.json_response(data, status=status, headers=NO_STORE)

        if not request.secure:
            return reply({"error": "请通过 HTTPS 设置管理口令。"}, 403)
        try:
            body = await request.json()
            if not isinstance(body, dict):
                raise ValueError
        except ValueError:
            return reply({"error": "请求格式不对。"}, 400)
        try:
            token = await asyncio.to_thread(
                control.set_admin_password, self.config, request.headers.get("X-Gateway-Token", ""),
                body.get("password"), current=body.get("current"), setup_code=body.get("setupCode"),
            )
        except admin_password.PasswordError as error:
            return reply({"error": str(error)}, 400)
        except PermissionError as error:
            await asyncio.sleep(1)
            return reply({"error": str(error)}, 403)
        except OSError:
            return reply({"error": "无法保存管理口令。"}, 500)
        return reply({"token": token})

    async def handle_control(self, request):
        """Body: {"action": ..., "device": <board id>, "value": ...}."""
        if not self._token_ok(request):
            return web.json_response({"error": "要先输入口令"}, status=401)
        try:
            body = await request.json()
            action = body["action"]
        except (ValueError, KeyError, TypeError):
            return web.json_response({"error": "请求格式不对"}, status=400)
        try:
            if action in control.MUSIC_ACTIONS:
                return web.json_response(await control.music_action(action, body.get("value")))
            if action == "firmware_delete":
                await asyncio.to_thread(firmware.delete, str(body.get("value") or ""))
                return web.json_response({"message": "删掉了。"})
            if action == "firmware_now":
                name = str(body.get("value") or "")
                if firmware.path_of(name) is None:
                    return web.json_response({"error": "没有这个固件文件"}, status=400)
                conn, reason = _board_conn(body.get("device"))
                if conn is None:
                    return web.json_response({"error": reason.replace("再马上运行", "再点")}, status=409)
                await firmware.upgrade_now(conn, firmware.download_url(self.config, name))
                return web.json_response({"message": "板子开始下载固件（屏幕上有进度），装好会自己重启；"
                                                     "重启后几十秒内这里的版本号会变。下载时不要断电。"})
            if action == "board_wake_word":
                conn, reason = _board_conn(body.get("device"))
                if conn is None:
                    return web.json_response({"error": reason.replace("再马上运行", "再点")}, status=409)
                return web.json_response(await control.board_wake_word(self.config, conn, body.get("value")))
            if action == "board_subtitle_mode":
                full_id, reason = _board_id(body.get("device"))
                if full_id is None:
                    return web.json_response({"error": reason}, status=400)
                conn, _ = _board_conn(full_id)
                return web.json_response(await control.board_subtitle_mode(full_id, body.get("value"), conn=conn))
            if action in control.SETTING_ACTIONS:
                return web.json_response(await control.settings_action(self.config, action, body.get("value")))
            if action in speaker_flash.ACTIONS:
                return web.json_response(await speaker_flash.act(self.config, action, body.get("value")))
            if action in speaker_setup.ACTIONS:
                return web.json_response(await speaker_setup.act(self.config, action, body.get("value")))
            if action in speaker_control.ACTIONS:
                return web.json_response(await speaker_control.act(self.config, body.get("device"), action,
                                                                    body.get("value")))
            if action not in control.BOARD_ACTIONS:
                return web.json_response({"error": f"不认识的操作 {action}"}, status=400)
            conn, reason = _board_conn(body.get("device"))
            if conn is None:
                return web.json_response({"error": reason.replace("再马上运行", "再点")}, status=409)
            return web.json_response(await control.board_action(conn, action, body.get("value")))
        except (control.ControlError, firmware.FirmwareError) as e:
            return web.json_response({"error": str(e)}, status=400)

    async def handle_firmware(self, request):
        """Body: a xiaozhi.bin; query: device (board id), force=1 for the same or an older version.
        Checked against the board (core/gateway/firmware.py), then kept in data/bin/."""
        if not self._token_ok(request):
            return web.json_response({"error": "要先输入口令"}, status=401)
        device = (request.query.get("device") or "").strip().lower()
        found = [k for k in list(status._boards) if device and k.lower().endswith(device)]
        if len(found) != 1:
            return web.json_response({"error": "找不到这块板子" if not found else "有好几块板子对得上"}, status=400)
        image = bytearray()
        async for chunk in request.content.iter_chunked(64 * 1024):
            image += chunk
            if len(image) > firmware.MAX_SIZE:
                return web.json_response({"error": "文件超过 8 MB，不像是固件"}, status=413)
        try:
            info = firmware.check(bytes(image), status._boards[found[0]])
            if not info["newer"] and request.query.get("force") != "1":
                return web.json_response({"confirm": f"这份固件是 {info['version']}，板子上是 {info['board_version']}："
                                                     "不比板子上的新。还要传吗？", **info}, status=409)
            info["file"] = await asyncio.to_thread(firmware.save, bytes(image), info["model"], info["version"])
        except firmware.FirmwareError as e:
            return web.json_response({"error": str(e)}, status=400)
        return web.json_response(info)

    async def handle_assets(self, request):
        path = wake_assets.path_of(request.match_info.get("filename", ""))
        if path is None:
            raise web.HTTPNotFound()
        return web.FileResponse(path, headers={"Content-Type": "application/octet-stream"})

    async def handle_wake_word(self, request):
        """Body: the board's current assets image; query: device, text, command, reboot=0|1."""
        if request.remote not in LOCAL and not (control.password_required(self.config) and self._token_ok(request)):
            return web.json_response({"error": "要在运行后端的这台电脑上改，或者先在网关页面输入口令"}, status=403)
        source = bytearray()
        async for chunk in request.content.iter_chunked(64 * 1024):
            source += chunk
            if len(source) > MAX_ASSETS:
                return web.json_response({"error": "资源包超过 8 MB"}, status=413)
        conn, reason = _board_conn(request.query.get("device"))
        if conn is None:
            return web.json_response({"error": reason}, status=409)
        try:
            result = await wake_assets.change_wake_word(
                conn, bytes(source), request.query.get("text", ""), request.query.get("command", ""),
                reboot=request.query.get("reboot", "1") != "0")
        except ValueError as e:
            return web.json_response({"error": str(e)}, status=400)
        except RuntimeError as e:
            return web.json_response({"error": str(e)}, status=502)
        info = status._boards.get(conn.device_id, {})
        return web.json_response(result | {"board": status.board_name(info.get("type")), "version": info.get("version", "")})
