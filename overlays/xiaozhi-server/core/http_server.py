import asyncio
import os
import ssl
from aiohttp import web
from config.logger import setup_logging
from core.api.ota_handler import OTAHandler
from core.api.vision_handler import VisionHandler
from core.api.bot_reply_handler import BotReplyHandler
from core.gateway import admin_password, control
from core.gateway.page import GatewayPageHandler

TAG = __name__


class SimpleHttpServer:
    def __init__(self, config: dict):
        self.config = config
        self.logger = setup_logging()
        self.ota_handler = OTAHandler(config)
        self.vision_handler = VisionHandler(config)
        self.bot_reply_handler = BotReplyHandler(config)
        self.gateway_page_handler = GatewayPageHandler(config)

    def _get_websocket_url(self, local_ip: str, port: int) -> str:
        """获取websocket地址

        Args:
            local_ip: 本地IP地址
            port: 端口号

        Returns:
            str: websocket地址
        """
        server_config = self.config["server"]
        websocket_config = server_config.get("websocket")

        if websocket_config and "你" not in websocket_config:
            return websocket_config
        else:
            return f"ws://{local_ip}:{port}/xiaozhi/v1/"

    async def start(self):
        try:
            server_config = self.config["server"]
            read_config_from_api = self.config.get("read_config_from_api", False)
            host = server_config.get("ip", "0.0.0.0")
            port = int(server_config.get("http_port", 8003))

            if port:
                app = web.Application()

                if not read_config_from_api:
                    # 如果没有开启智控台，只是单模块运行，就需要再添加简单OTA接口，用于下发websocket接口
                    app.add_routes(
                        [
                            web.get("/xiaozhi/ota/", self.ota_handler.handle_get),
                            web.post("/xiaozhi/ota/", self.ota_handler.handle_post),
                            web.options(
                                "/xiaozhi/ota/", self.ota_handler.handle_options
                            ),
                            # 下载接口，仅提供 data/bin/*.bin 下载
                            web.get(
                                "/xiaozhi/ota/download/{filename}",
                                self.ota_handler.handle_download,
                            ),
                            web.options(
                                "/xiaozhi/ota/download/{filename}",
                                self.ota_handler.handle_options,
                            ),
                        ]
                    )
                # 添加路由
                app.add_routes(
                    [
                        web.get("/mcp/vision/explain", self.vision_handler.handle_get),
                        web.post(
                            "/mcp/vision/explain", self.vision_handler.handle_post
                        ),
                        web.options(
                            "/mcp/vision/explain", self.vision_handler.handle_options
                        ),
                        web.post("/bot/reply", self.bot_reply_handler.handle_post),
                        # Gateway page (core/gateway/page.py)
                        web.get("/gateway", self.gateway_page_handler.handle_page),
                        web.get("/gateway/api/status", self.gateway_page_handler.handle_status),
                        web.post("/gateway/api/ag-pairing", self.gateway_page_handler.handle_ag_pairing),
                        web.post("/gateway/api/admin-password", self.gateway_page_handler.handle_admin_password),
                        web.get("/gateway/assets/{filename}", self.gateway_page_handler.handle_assets),
                        web.post("/gateway/api/wake_word", self.gateway_page_handler.handle_wake_word),
                        web.post("/gateway/api/firmware", self.gateway_page_handler.handle_firmware),
                        web.post("/gateway/api/login", self.gateway_page_handler.handle_login),
                        web.post("/gateway/api/control", self.gateway_page_handler.handle_control),
                    ]
                )

                # 运行服务
                runner = web.AppRunner(app)
                await runner.setup()
                site = web.TCPSite(runner, host, port)
                await site.start()
                cert = os.environ.get("VOICE_GATEWAY_TLS_CERT")
                key = os.environ.get("VOICE_GATEWAY_TLS_KEY")
                if cert or key:
                    if not cert or not key:
                        raise ValueError("Both VOICE_GATEWAY_TLS_CERT and VOICE_GATEWAY_TLS_KEY are required")
                    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                    tls.load_cert_chain(cert, key)
                    admin_site = web.TCPSite(
                        runner, host, int(os.environ.get("VOICE_GATEWAY_TLS_PORT", "8443")), ssl_context=tls,
                    )
                    await admin_site.start()
                    nas_url = os.environ.get("VOICE_NAS_MANAGEMENT_URL")
                    if nas_url:
                        print(f"[Voice Bridge] 管理页 {nas_url}", flush=True)
                        try:
                            code = None if control.password_required(self.config) else admin_password.issue_setup(first_only=True)
                        except (OSError, ValueError):
                            self.logger.bind(tag=TAG).warning("无法生成首次设置码，请使用容器终端检查管理员配置。")
                            code = None
                        if code:
                            print(f"[Voice Bridge] 首次设置码（10 分钟有效） {code}", flush=True)
                            print("[Voice Bridge] 打开管理页，进入「设备 → 管理口令」，输入设置码并创建管理员口令。", flush=True)

                # 保持服务运行
                while True:
                    await asyncio.sleep(3600)  # 每隔 1 小时检查一次
        except Exception as e:
            self.logger.bind(tag=TAG).error(f"HTTP服务器启动失败: {e}")
            import traceback

            self.logger.bind(tag=TAG).error(f"错误堆栈: {traceback.format_exc()}")
            raise
