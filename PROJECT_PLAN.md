# 小依跳绳｜本地自动计数 App 项目计划

- 日期：2026-11-20
- 版本：研究与实施建议 v1.0
- 状态：P0 + P1 开发与构建进行中（Antigravity 首版交付，后续由 Codex 接手 P2 收尾）

以上为立项时状态。当前功能、构建和验收记录见 [README](README.md) 与 [交接说明](HANDOFF.md)。

## 1. 建议直接采用的路线
先做 Android 原生，在现有 S25U 上收敛：Google 官方 MediaPipe 相机示例 + 轻量人体姿态模型 + 专门的跳跃事件计数逻辑 + 本地数据库。Antigravity 完成第一版，Codex 接手修正计数、时钟边界、性能和保存问题。

技术栈：
- Kotlin + Jetpack Compose (Material 3)
- CameraX (Preview + ImageAnalysis + VideoCapture 可选本地录像)
- MediaPipe Tasks Vision (`com.google.mediapipe:tasks-vision`) + 内置 `pose_landmarker_lite.task`
- 独立 `JumpCounter`（图像坐标身体位移、单调时基、躯干尺度校准、多信号交叉验证、上升-下降-落地状态机、停顿/丢失半周期重置、识别缺口标记）
- `SessionController`（倒数3秒统一启动、计时跳 30/60/120/自定义秒、计数跳 500/自定义次、在途帧边界与幂等保存、内置离线音效/TTS提示）
- Room 本地数据库（训练会话记录、家长手动修正保留原始值、训练中轻量检查点、今日/周/月统计、同模式同目标无缺口未修正最佳成绩、CSV导出与JSON备份恢复去重）
- 本地视频回放复核入口（支持导入/选择本地视频逐帧走同一套 `PoseLandmarker` + `JumpCounter` 管线，输出逐跳事件时间戳列表与多计/漏计复核信息）
