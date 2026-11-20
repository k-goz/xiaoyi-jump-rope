# 小依跳绳 (Xiaoyi Jump Rope)｜本地自动计数 Android App

面向家庭自用（目标真机：三星 Galaxy S25 Ultra）的纯本地、无账号、离线跳绳自动计数应用。

---

## 1. 核心特性
- **实时相机与超大数字显示**：默认竖屏，支持前后摄像头切换；实时绘制人体姿态骨架；超大字体显示跳绳次数（`108sp`）和倒计时/耗时，几米外清晰可读。
- **高灵敏度自动计数与多人主角锁定 (`JumpCounter v1.3`)**：
  - **支持全身与仅上半身入镜**：只需双肩清晰入镜即可锁定并准确计数；全身入镜用肩髋距校准，仅上半身入镜按肩宽自适应换算，不再强求双脚全程入画。
  - **局部波谷→波峰→回落检测**：实时追踪每一跳的局部起跳波谷与波峰振幅，解决起跳前微屈膝、含胸前倾或高速快跳时的漏拍问题。
  - **多人场景主角锁定 (`Target Lock`)**：同时检出画面内多人（`numPoses = 4`），按位置、高度与体型持续锁定跳绳主角，旁边有人经过时自动忽略路人（主角亮青色骨架，路人淡灰色骨架），不打断正常计数。
  - **停跳不加数、恢复接着数**：孩子绊绳停下或弯腰捡绳时不加数、不清零，重新起跳直接接着累计，无须重新按开始。
- **两种训练模式 + 计时跳木鱼节拍器 (`SessionController`)**：
  - **计时跳**：30秒 / 60秒 / 120秒 / 自定义秒。支持可选**木鱼节拍器**：开启后可设定目标次数（如 30 秒跳 100 次），按均匀拍频自动打出木鱼「笃」声节奏，与跳绳计数「滴」声清晰区分。
  - **计数跳**：50次 / 100次 / 300次 / 500次 / 自定义次数。倒数 3 秒结束（`t0`）开始计时，在第 N 次确认落地时刻立即锁定结束并保存一次。
- **纯本地历史、统计与备份 (`Room`)**：
  - **历史记录**：保存每场稳定 UUID、日期/时区、模式、目标、算法原始次数、家长手动修正次数（保留原始值并标注已修正）、总耗时、完成/提前结束/中断状态、识别缺口标记。
  - **训练中轻量检查点**：每 5 次跳跃或每 5 秒自动写入 `IN_PROGRESS` 检查点；切后台、锁屏、来电或异常退出自动转为「中断」记录，不丢失已确认次数。
  - **统计与 PB 榜**：今日总数、训练场次、近 7 天/30 天趋势图；个人最好成绩（PB）仅在**同模式、同目标、完整完成、无识别缺口、未手动改数**记录中独立比较（30秒、60秒、500次绝不混排）。
  - **导入导出**：支持导出 UTF-8 BOM `CSV` 表格、导出 `JSON` 完整备份及按记录 ID 去重恢复。
- **本地视频回放复核工具 (`回放复核` 页)**：
  - 支持选择手机本地视频或应用内开启「保存本次录像」录制的视频，按 30FPS 逐帧走同一套 `PoseLandmarker Lite` + `JumpCounter` 管线，输出逐跳「起跳 → 峰值 → 落地」精确时刻表及与人工实数的差值，用于定位多计与漏计。
- **100% 离线与隐私保护**：
  - `pose_landmarker_lite.task` 模型与合成提示音随安装包内置，新安装首次启动即可在飞行模式下完整使用。
  - `AndroidManifest.xml` 已显式剥离 `INTERNET` 与 `ACCESS_NETWORK_STATE` 权限，禁云备份，原始视频不入 Git。

---

## 2. 构建与安装到三星 S25U

### 环境要求
- macOS (Apple Silicon)
- JDK 21：`/Applications/Android Studio.app/Contents/jbr/Contents/Home`
- Android SDK：`/Users/king/Library/Android/sdk`（API 35, Build-Tools 35.0.0, Platform-Tools）

### 一键编译与单元测试
```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
export ANDROID_HOME="/Users/king/Library/Android/sdk"
export PATH="/Users/king/.local/bin:$ANDROID_HOME/platform-tools:$JAVA_HOME/bin:$PATH"

cd /Users/king/AI/jump-number
./gradlew testDebugUnitTest assembleDebug assembleRelease
```
- 生成的固定签名安装包路径：
  - Debug 包（已使用固定家庭自用签名）：`app/build/outputs/apk/debug/app-debug.apk`
  - Release 包（同签名）：`app/build/outputs/apk/release/app-release.apk`

### 通过 USB / ADB 安装或覆盖更新到 S25U
1. 在 S25U「设置 → 开发者选项」中开启 **USB 调试**，用数据线连接 Mac 并点击手机弹窗「允许 USB 调试」。
2. 执行覆盖安装（保留已有历史数据库）：
```bash
adb devices -l
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## 3. 最少需要的真实样本清单（供后续真机精度校准）
当前已完成全部工程功能与合成轨迹单元测试，**尚未宣称女儿真实场景准确率已验证**。建议在女儿日常练习时顺手保留 **8–12 段短片**（另留 2–3 段不参与调参做最终验收），存放于本机 `/Users/king/AI/jump-number/samples/`（已在 `.gitignore` 排除，不会进入 Git）：
1. **普通节奏基础单摇 100 次**（2 段）：检验多计 + 漏计合计是否 ≤ 2 次。
2. **儿童小幅快速跳**（1–2 段）：检验最小有效峰值比例 (`minPeakRatio`) 与帧率表现。
3. **慢跳与节奏变化**（1 段）：检验周期上限与慢速起落。
4. **绊绳停顿 → 原地休息 → 重新起跳**（2 段）：检验停跳不加数、恢复第一帧不多加。
5. **负样本：弯腰捡绳、整理绳子、原地走动/准备动作**（2 段）：检验是否 0 误加。
6. **边界环境：普通室内灯光、稍远/稍近站位、家人从背景路过**（2 段）：检验尺度自适应与多人干扰冻结提示。
