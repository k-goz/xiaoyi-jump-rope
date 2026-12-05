# 小依跳绳

在 Android 手机上的本地跳绳计数器。训练、姿态识别、录像和历史数据都在设备上处理，无需账号或联网。目标真机为三星 Galaxy S25 Ultra。

## 使用

1. 打开「训练」并允许使用相机。相机与姿态引擎就绪后即可点击开始，倒数 3 秒期间退后站稳并让双肩清楚入镜即可（全身入镜时算法额外参考髋部与脚踝）。
2. 在「调整目标」选择计时跳或计数跳。计时跳有 30、60、120 秒预设和自定义时长，可开启高穿透木鱼节拍器（开启后自动静默普通单跳「滴」声，只留清晰木鱼节奏与每 50 次里程碑轻响）。计数跳有 50、100、300、500 次预设和自定义目标。
3. 倒数 3 秒后起跳。停顿可继续同一场训练。主角出画或识别中断时暂停确认跳数，画面恢复后继续。切后台时，已开始的训练按「中断」保存。

- 「历史」可查看逐跳时刻、修正次数、导出 CSV、备份和恢复 JSON。修正后仍保留算法原始值。恢复按记录 ID 去重，并提示跳过的无效条数。
- 「统计」显示今日与近 7 天、30 天数据。个人最好成绩按模式和目标分别比较，要求完整完成、无识别缺口、未人工修正。
- 在「设置」可为当前应用运行开启录像。录像默认关闭，无麦克风权限。保存成功的录像位于应用私有目录，可在「回放复核」删除。JSON 备份与 CSV 包含训练记录，视频需单独保留原件。
- 「回放复核」可选择最长 3 分钟的短片或已保存录像。可以取消分析、拖动进度或点击逐跳时刻定位。视频使用近邻帧采样，时刻属于算法估计。人工总数与识别总数相同，也有可能同时存在漏计和多计。

## 构建和升级

需要 JDK 17+、Android SDK API 36、Build-Tools 35.0.0 与 Platform-Tools。本机验证使用 Android Studio 自带的 JDK 21。

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

安装包在 `app/build/outputs/apk/{debug,release}/`。当前版本为 `1.1.0`，Android 版本号为 `2`。

- 家庭自用包继续使用 `keystore/xiaoyi-release.jks`。将 `storePassword`、`keyAlias`、`keyPassword` 配置在本机忽略的 `keystore/signing.properties`，也可使用 `XIAOYI_KEYSTORE_PASSWORD`、`XIAOYI_KEY_ALIAS`、`XIAOYI_KEY_PASSWORD` 环境变量。环境变量优先。
- 普通克隆在没有该密钥库时可构建系统调试签名包，生成的发布包缺少签名。已安装家庭版的设备使用同签名 APK 覆盖安装，以保留本机记录。

```bash
"$ANDROID_HOME/platform-tools/adb" devices -l
"$ANDROID_HOME/platform-tools/adb" install -r app/build/outputs/apk/release/app-release.apk
```

## 真机验收

模拟器和合成动作可以检查流程和计数条件。实际计数准确率、连续使用温度、实时帧率及录像组合仍需 Galaxy S25 Ultra 验收。使用本人有权处理的本地短片，覆盖正常 100 跳、仅上半身快跳、绊绳停顿后续跳、弯腰捡绳、路人经过和低光。逐跳标注真实落地，再对照 App 的事件时刻与总数。样本目录 `samples/` 已排除在 Git 之外。
