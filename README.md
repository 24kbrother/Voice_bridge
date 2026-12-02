# 悟空语音 · Voice_bridge

由 OH2P 衍生的 Aura Grid Pro 语音网关。当前目录记录 10.0.0.7 的源码基线和生效覆盖文件，界面及运行时品牌文字沿用同步时的版本。

- `upstream/` 是服务器源码快照。小智后端许可证保存在原路径。
- `overlays/xiaozhi-server/` 按镜像内的相对路径保存所有已识别的生效代码覆盖。
- `overlays/speaker-audio/` 保存与运行中提示音校验值一致的资源。
- 根目录原 OH2P 文件和 Git 历史来自本地提交 `5a4894f`。这些文件用于追溯和运行原有测试。
- `deploy/Dockerfile.overlay` 将生效覆盖应用到指定 OH2P 基础镜像。

详见 [同步和重建说明](docs/BASELINE.md)。

## 开发文档

以下交接记录和操作手册对应 [`feature/rbac-oh2p`](https://github.com/24kbrother/Voice_bridge/tree/feature/rbac-oh2p) 的开发版本。文档中的构建、安装与接入步骤以该分支的脚本和功能为准。

- [悟空语音与 Aura Grid Pro 开发交接](docs/2026-11-21-voice-ag-handoff.md)
- [悟空语音一键部署改造交接](docs/2026-11-23-install-handoff.md)
- [工作室小爱音箱 Pro 刷机与出厂登记 SOP](docs/工作室刷机SOP.md)
