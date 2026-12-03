# 开发目录与交付约定

日常开发、代码审查和本地 Git 提交以 `Aura_Voice_Assistant/Voice_bridge` 为准。修改前从本仓库根目录运行 `git rev-parse --show-toplevel`，确认工作区是 Voice_bridge。

| 工作内容 | 修改位置 |
| --- | --- |
| 网关协议、设备接入、语音服务 | `overlays/xiaozhi-server/` |
| 容器构建、安装和更新 | `deploy/` |
| OH2P 客户端和启动脚本 | `devices/oh2p-speaker/` |
| ESP32-S3-BOX-3 机器人版 | `devices/esp32-s3-box3/robot/` |
| ESP32-S3-BOX-3 唤醒版 | `devices/esp32-s3-box3/wake/` |
| X08A Android 应用 | `devices/x08a-display-app/` |

`AI_Speaker` 留作工具箱、上游参考和实机备份。修改设备功能时更新本仓库对应型号的源码和文档。需要从工具箱带入文件时，复制所需文件并记录来源。网关对工具箱的外部构建依赖见 [构建说明](docs/BUILD.md)。

网关部署到测试机前先提交本地改动，并记录候选镜像标签、Git 提交和镜像 ID。设备端测试记录使用的型号、固件或 APK 版本。网关构建、Android 应用构建和 BOX-3 固件构建各自独立。

## 镜像构建与离线交付

- 构建输出目录和包内文件统一使用 ASCII 文件名，安装说明固定使用 `install.md`，正文使用中文。
- 修改包内文件名称或内容时，同步更新构建脚本、文档引用和 `SHA256SUMS`，并在打包后核对归档文件名。Compose 修改前先校验原始交付文件。
- 构建入口、版本记录和交付验收见 [镜像构建与部署规范](docs/BUILD.md)。
