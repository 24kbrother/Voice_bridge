# X08A 开发与实机维护归档

归档日期 2026-12-01。产品名为悟空语音（Aura Voice），首个设备型号为 X08A。Android 包名沿用 `com.auragrid.x08a`，实机当前基线为 0.9.14。安装包名称和 Android 桌面标签沿用当前构建配置。

## 构建与实机验证

项目的 `build_and_install.sh` 负责同步到已配置的编译机，构建 Debug APK，再通过 ADB 安装。操作前运行 `adb devices -l` 核对设备。纯构建在具备 SDK 和所需 AAR 的环境运行 `gradle assembleDebug`。安装后以 `dumpsys package` 的更新时间、前台 Activity 和 WebSocket hello 确认部署。

常用诊断包括 `adb logcat -s AuraX08A`、`adb shell dumpsys audio` 和 `adb shell dumpsys media.audio_flinger`。先记录系统媒体音量档位，再按首帧、自然插话和播放结束时间对齐。分享日志前去除网关令牌、设备标识、内网拓扑和识别文本。

## 当前验证结果

- 本机测试偏好 `VOIP_AEC`。这一模式使用 Android `VOICE_COMMUNICATION` 单通道采集，并用应用侧播放 PCM 作为回声参考。
- 同一设备在较高音量时更容易复现自打断。已捕获 65% 下的自然插话触发。仍需用现场是否有人说话来判断单次触发的声源。
- 唤醒提示音为 B，结束提示音为 D。原始音样在 [audio-samples/2026-12-01](../audio-samples/2026-12-01/)。
- 语义结束链路已在实机验证。Voice_bridge 已下发动作，App 停止上传并完整播放 D。客户端基线包含提交 `ac8859a`，对应 Voice_bridge 变更为 `46bb29e`。

## 历史记录索引

完整设备准备、早期音频调试和性能优化沿用项目上一级目录的原始记录。

- [实机开发与刷机归档](archive/Aura_Grid_X08A_实机开发与刷机归档_2026-11-30.md)
- [优化执行与右侧菜单交接](archive/Aura_Grid_X08A_优化执行与右侧菜单异常分析交接_2026-12-01.md)
- [双缓冲残影复盘](archive/Aura_Grid_X08A_双缓冲残影与动画重影问题复盘与修复_2026-12-01.md)
- [发热与 GPU 优化方案](archive/Aura_Grid_X08A_发热与GPU负载优化方案_2026-12-01.md)
