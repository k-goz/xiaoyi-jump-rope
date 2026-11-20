# HANDOFF｜小依跳绳 (Antigravity → Codex 交接说明)

- **当前版本**：`1.0.0` (`versionCode = 1`)
- **工程路径**：`/Users/king/AI/jump-number`
- **固定 Application ID**：`com.xiaoyi.jumprope`
- **固定签名材料**：`keystore/xiaoyi-release.jks`（`debug` 与 `release` 均已绑定 `familySigning`，Alias: `xiaoyi_key`，默认口令 `xiaoyi2026`，支持跨工具无缝 `adb install -r` 覆盖升级不丢数据库）
- **内置模型**：`app/src/main/assets/pose_landmarker_lite.task` (MediaPipe Pose Landmarker Lite FP16, SHA256: `59929e1d1ee95287735ddd833b19cf4ac46d29bc7afddbbf6753c459690d574a`)

---

## 1. 构建与验证命令
```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
export ANDROID_HOME="/Users/king/Library/Android/sdk"
export PATH="/Users/king/.local/bin:$ANDROID_HOME/platform-tools:$JAVA_HOME/bin:$PATH"

cd /Users/king/AI/jump-number
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

---

## 2. 核心模块与计数/时钟口径
1. **`counter/JumpCounter.kt`（纯 Kotlin 状态机，实时与回放共用）**
   - **坐标系**：仅使用 MediaPipe 归一化图像坐标 (`result.landmarks()`)，向上高度定义为 `upY = 1f - y`。不使用 `worldLandmarks`。
   - **固定权重与尺度校准**：使用双肩 (11,12) 与双髋 (23,24) 固定 `0.5/0.5` 权重计算躯干中心高度 `bodyUpY`，避免因脚踝单帧丢失导致均值跳变；站立稳定时缓慢更新躯干垂直尺度 `calibratedTorsoLength = shoulderUpY - hipUpY`。
   - **防弯腰捡绳误计**：当 `rawTorsoLength < calibratedTorsoLength * minUprightTorsoRatio (0.76f)` 或 `deltaUp < -0.075f * calibratedTorsoLength` 时判定为弯腰/下蹲，重置未完成周期且**冻结站立基线更新**，防止直立起身回正时产生假峰值。
   - **周期状态机**：`CALIBRATING -> GROUNDED -> ASCENDING -> DESCENDING -> GROUNDED`。要求双肩与双髋同步上升超过 `riseStartRatio (0.052)` 进入 `ASCENDING`，峰值超过 `minPeakRatio (0.080)` 且回落超过 `hysteresisDropRatio (0.032)` 进入 `DESCENDING`，回落至 `max(0.032 * torso, 0.36 * peak)` 且周期时长在 `130..950ms`、距上次落地 `>= 165ms`、脚踝可见时满足 `minAnkleRiseRatio (0.025)` 即确认落地 `+1`。
   - **识别缺口 (`hasTrackingGapInSession`)**：`PoseLandmarker` 配置 `numPoses = 2`。当无人、核心点低置信度、多人同时入镜、水平位置突变 (`> 0.25`) 或帧间隔 `> 500ms` 时，冻结计数、丢弃半次动作、标记识别缺口，恢复后需连续 `3` 帧稳定站立才重新允许起跳。

2. **`session/SessionController.kt`（会话时钟与边界控制）**
   - **统一单调时基**：实时相机帧采集时刻与会话计时器统一采用 `SystemClock.elapsedRealtime()`。
   - **倒数与开始**：倒数 3 秒结束时刻定为 `t0ElapsedMs`。
   - **计时跳边界**：截止时刻 `deadlineElapsedMs = t0 + durationMs`。到点立即播放完成提示音，进入 `DRAINING_IN_FLIGHT`（最长 `150ms`）仅接纳 `captureTimestampMs <= deadlineElapsedMs` 的在途帧，拒绝截止后采集的帧，并通过 `isSettled` 锁确保只结算保存一次。
   - **计数跳边界**：在第 N 次确认落地 (`confirmedCount >= targetCount`) 时立即加锁结算，`totalDurationMs = event.landingTimestampMs - t0ElapsedMs`（包含中途休息和绊绳），后续在途回调绝不累加到 N+1 或重复保存。
   - **生命周期中断**：`ON_STOP`（切后台/锁屏/来电）或相机权限撤回时立即按 `INTERRUPTED` 保存已确认次数。

3. **`data/`（Room 持久化与统计口径）**
   - 数据库：`xiaoyi_jumprope.db` (`version = 1`，已导出 schema 至 `app/schemas/`，禁 `fallbackToDestructiveMigration`)。
   - 空库不预置任何演示数据；启动时自动将异常退出的 `IN_PROGRESS` 检查点恢复为 `INTERRUPTED`。
   - 主统计使用 `finalCount = correctedCount ?: algorithmRawCount`；个人最好成绩 (PB) 严格限制为同模式、同目标、`COMPLETED`、`!hasTrackingGap`、`!isManuallyCorrected`。

---

## 3. 已验证场景与待 Codex 收尾事项 (P2)
- **已验证**：
  - 本地 Gradle 编译、Room KSP 代码生成、APK 打包及固定签名验证通过。
  - Manifest 合并检查通过（已确认最终 APK 无 `INTERNET` 权限）。
  - `JumpCounterAndSessionTest` 单元测试通过：覆盖 100 次连续儿童小幅跳、绊绳停顿+弯腰捡绳负样本+恢复续跳、半跳出画/遮挡丢弃半周期并标缺口、计时截止在途帧结算与幂等单次保存、PB 统计隔离口径。
- **尚未验证 / 待 Codex 接手 (P2)**：
  1. **真机与女儿真实样本校准**：当前 S25U 尚未通过 USB 连接本机，且 `/Users/king/AI/jump-number/samples/` 暂无女儿真实跳绳视频样本。待家长放入真实失败/边缘片段后，使用 App 内「回放复核」页或本地测试核对逐跳事件位置，微调 `JumpCounterConfig` 阈值（如 `minPeakRatio`、`hysteresisDropRatio`、`minUprightTorsoRatio`）。
  2. **S25U 持续 10 分钟真机性能与发热检查**：在 S25U 上观察「设置」底部显示的实时推理 FPS、帧间隔和延迟，评估 CPU vs GPU delegate 在 10 分钟连续使用下的稳定性。
