[English](README.md) | 简体中文 | [Русский](README.ru.md)

# PulseLoopInstant

> ⚠️ **免责声明：** 本软件按“现状”提供，**并非医疗应用**，智能戒指亦非医疗器械。本项目端侧 DSP 算法输出的指标（心率、RMSSD、SDNN、SQI 等）与健康总结仅用于个人科研探索与日常健康趋势参考，不构成任何医疗诊断或临床建议。如有健康问题，请务必咨询专业医生。

<p align="center">
  <a href="docs/images/thumbnail.png">
    <img src="docs/images/thumbnail.png" alt="PulseLoopInstant">
  </a>
</p>

## 项目简介

**PulseLoopInstant** 是基于开源智能戒指伴侣应用 [PulseLoop Android](https://github.com/foureight84/PulseLoopAndroid)（移植自 [PulseLoop iOS](https://github.com/saksham2001/PulseLoopiOS)）打造的增强分支。项目重点针对 **Yucheng YCBT / SmartHealth** 系列智能戒指（如 **Smart Ring 9676**），解锁了 **25 Hz 双路原始光电波形（Green + IR）流式采集**、**端侧实时 DSP 信号处理**、**高精度逐拍 HRV（RMSSD / SDNN）**、**运动模式自适应心率融合**、**MQTT 实时遥测** 以及 **简体中文（`zh-CN`）完整本地化**。

与上游一致，应用通过低功耗蓝牙（BLE）直连戒指，无需厂商云端或账号登录，所有数据均保存在本地 Room 数据库中，同时兼容 56ff/Jring、YCBT/SmartHealth、Colmi/Yawell QRing、CRP、LuckRing 与 RWfit 等多平台戒指家族。

---

## 核心特性与技术实现

### 1. 历史 HRV (`sdnn`) 解码修复
* **文件：** [`app/src/main/java/com/pulseloop/ring/YCBTHealthRecords.kt`](app/src/main/java/com/pulseloop/ring/YCBTHealthRecords.kt)
* 修正 `YCBTHealthRecords.bodyData`（`0x33` / `0x34` 身体数据记录，每条 28 字节）解码逻辑：优先读取偏移 `14..15` 处的 16 位无符号整数作为毫秒级 `sdnn`（`YCBTBytes.u16(r, 14)`），替代原先偏移 `6..7` 处的 `0–10` 分制评分，同时保留对旧版固件的回退兼容性。

### 2. YCBT 多光电波协议扩展
* **文件：**
  * [`app/src/main/java/com/pulseloop/ring/YCBTProtocol.kt`](app/src/main/java/com/pulseloop/ring/YCBTProtocol.kt)
  * [`app/src/main/java/com/pulseloop/ring/YCBTEncoder.kt`](app/src/main/java/com/pulseloop/ring/YCBTEncoder.kt)
  * [`app/src/main/java/com/pulseloop/ring/YCBTDecoder.kt`](app/src/main/java/com/pulseloop/ring/YCBTDecoder.kt)
  * [`app/src/main/java/com/pulseloop/ring/RingDecodedEvent.kt`](app/src/main/java/com/pulseloop/ring/RingDecodedEvent.kt)
* 新增 `03 0b`（`appControlWave`，对应 `YCBTWaveControl.startMulPpg()` / `stopMulPpg()` 与 `YCBTEncoder.mulPpgStart()` / `mulPpgStop()`）多光电波形开关指令（`TYPE_MUL_PPG = 0x04`）。
* 在 `YCBTDecoder.decodeMulPpg` 中实现 `06 0f`（`Real_UploadMulPhotoelectricWaveform`）帧解码，解析 `sampleType`、8-bit `seq` 序号以及 25 Hz 双路 32-bit LE（`Green + IR`，并兼容可选 `Red` 通道）原始 ADC 样本，输出 `RingDecodedEvent.MulPpgWaveform`。

### 3. 纯 Kotlin 端侧实时 PPG DSP 引擎
* **文件：** [`app/src/main/java/com/pulseloop/ring/PpgDspEngine.kt`](app/src/main/java/com/pulseloop/ring/PpgDspEngine.kt)
* 不依赖任何 Android Framework API，基于真实采集的 `06 0f` 帧在 [`PpgDspEngineTest.kt`](app/src/test/java/com/pulseloop/ring/PpgDspEngineTest.kt) 中完成数值与边界验证：
  * **因果 3 阶巴特沃斯 SOS Biquad 带通滤波：** `0.5–3.5 Hz @ 25 Hz`（3 级 Direct Form II Transposed 级联），每段执行稳态初始化（`initSteadyState`）并丢弃前 `1.5 s`（`38` 样本）启动瞬态。
  * **8-bit `seq` 逻辑采样时钟与丢包自动切段：** 跟踪循环 8-bit `seq` 序号；发生丢包时自动递增逻辑样本索引、切分 `segmentId` / `runId` 并重置 IIR 滤波器，杜绝跨缺口产生虚假心拍。
  * **4 s 滑窗（1 s 步长）Green–IR AC 皮尔逊相关系数 SQI 运动伪影门控：** 以 `sqiThreshold = 0.85` 判定信号质量，低于阈值的窗口将对应样本标记为运动伪影（`isArtifact = true`）。
  * **抗污染寻峰门限、亚采样插值与异常 IBI 过滤：** 采用 `min(localStd, localIqr * 0.58)` 局部抗污染显著度门限防止同相大振幅冲击压制后续平稳脉搏；对 `+Green BP` 收缩期波峰进行 3 点抛物线亚采样插值（消除 `25 Hz` 下 `40 ms` 量化台阶）；过滤 `350–1500 ms` 范围外及 `> 20%` 跳变的异常 IBI（由 5 拍局部中位数保护，避免单个启动异常值污染后续正常心拍）。
  * **全有界滑动窗口缓冲：** 对段内样本、已识别心拍、SQI 窗口、被拒 IBI 与 5 秒（`125` 点）实时波形队列均设定上限，支持长时间连续运行不膨胀。

### 4. 引用计数流控制器与诊断隐私保护
* **文件：**
  * [`app/src/main/java/com/pulseloop/ring/RawPpgStreamController.kt`](app/src/main/java/com/pulseloop/ring/RawPpgStreamController.kt)
  * [`app/src/main/java/com/pulseloop/diagnostics/DiagnosticsSubscriber.kt`](app/src/main/java/com/pulseloop/diagnostics/DiagnosticsSubscriber.kt)
  * [`app/src/main/java/com/pulseloop/diagnostics/DiagnosticsRedactor.kt`](app/src/main/java/com/pulseloop/diagnostics/DiagnosticsRedactor.kt)
* **`RawPpgStreamController`：** 通过 `TOKEN_WORKOUT`、`TOKEN_SPOT_MEASURE` 与 `TOKEN_SPO2_WEAR_PRECHECK` 进行引用计数管理（`0 -> 1` 发送启动指令，`1 -> 0` 发送停止指令），在蓝牙断连时自动复位消费者与 DSP 状态，避免向无效链路排队写指令或额外耗电。
* **`DiagnosticsSubscriber.shouldPersistRawPacket`：** 过滤高频 `MulPpgWaveform`（`06 0f`）波形包，防止 25 Hz 数据流冲刷 `raw_packets`（1,000 条保留上限）而挤出常规控制/同步诊断包。
* **`DiagnosticsRedactor`：** 将 `"mul_ppg_waveform"` 纳入 `HEALTH_KINDS` 脱敏集合，导出诊断报告时自动遮蔽光电采样载荷。

### 5. 双场景闭环（30s 高精度点测 UI + 运动模式 / MQTT 融合）
* **体征页 30s Raw PPG 高精度点测：**
  * [`app/src/main/java/com/pulseloop/ui/screens/RawPpgSpotDialog.kt`](app/src/main/java/com/pulseloop/ui/screens/RawPpgSpotDialog.kt)
  * [`app/src/main/java/com/pulseloop/ring/RawPpgSpotSettler.kt`](app/src/main/java/com/pulseloop/ring/RawPpgSpotSettler.kt)
  * [`app/src/main/java/com/pulseloop/ui/screens/Screens.kt`](app/src/main/java/com/pulseloop/ui/screens/Screens.kt)
  * 提供 `6s` 信号锁定进度提示、实时 `5s` 滤波绿光脉搏波 `Canvas` 绘制、SQI 红/绿灯运动伪影状态条、实时插值 HR / RMSSD / SDNN 指标展示及应用内指标说明，并在结束或手动结算时通过 `RawPpgSpotSettler` 自动保存最后一次干净锁定段的指标到 Room（`sourceRaw = "raw_ppg"`）。
* **运动模式融合与 MQTT 实时遥测：**
  * [`app/src/main/java/com/pulseloop/service/LiveWorkoutManager.kt`](app/src/main/java/com/pulseloop/service/LiveWorkoutManager.kt)
  * [`app/src/main/java/com/pulseloop/mqtt/MqttLivePublisher.kt`](app/src/main/java/com/pulseloop/mqtt/MqttLivePublisher.kt)
  * [`app/src/main/java/com/pulseloop/mqtt/MqttExporter.kt`](app/src/main/java/com/pulseloop/mqtt/MqttExporter.kt)
  * [`app/src/main/java/com/pulseloop/mqtt/MqttDiscovery.kt`](app/src/main/java/com/pulseloop/mqtt/MqttDiscovery.kt)
  * `LiveWorkoutManager.selectWorkoutHeartRate` 在流已锁定且 `SQI >= 0.85` 时优先采用滤波逐拍心率，锁定前或检测到运动伪影时平滑回退至戒指常规心率流。
  * MQTT 实时推送（约 `5 s` 节流）与 Home Assistant 自动发现实体新增 `sqi`、`is_artifact`、`ppg_hr_bpm`、`ppg_rmssd_ms`、`ppg_sdnn_ms` 字段。

### 6. 简体中文（`zh-CN`）完整支持
* **文件：**
  * [`app/src/main/res/values-zh-rCN/strings.xml`](app/src/main/res/values-zh-rCN/strings.xml)
  * [`app/src/main/java/com/pulseloop/util/LocaleFormats.kt`](app/src/main/java/com/pulseloop/util/LocaleFormats.kt)
  * [`app/src/main/java/com/pulseloop/coach/context/CoachLanguage.kt`](app/src/main/java/com/pulseloop/coach/context/CoachLanguage.kt)
* 完整覆盖应用主界面、Raw PPG 点测弹窗、运动记录、设置与校准、通知栏及桌面小组件；支持中文习惯的日期/24 小时制格式（`LocaleFormats`）；`CoachLanguage` 自动向系统提示词注入 `Simplified Chinese` 输出约束，确保 AI Coach 对话、每日总结与提醒均以简体中文回复。

### 7. YCBT 血氧活体脉搏预检与体征页按钮精简
* **文件：**
  * [`app/src/main/java/com/pulseloop/ring/RawPpgWearPrecheck.kt`](app/src/main/java/com/pulseloop/ring/RawPpgWearPrecheck.kt)
  * [`app/src/main/java/com/pulseloop/service/RingSyncCoordinator.kt`](app/src/main/java/com/pulseloop/service/RingSyncCoordinator.kt)
  * [`app/src/main/java/com/pulseloop/ui/screens/Screens.kt`](app/src/main/java/com/pulseloop/ui/screens/Screens.kt)
  * [`app/src/main/java/com/pulseloop/ui/screens/MeasurementModal.kt`](app/src/main/java/com/pulseloop/ui/screens/MeasurementModal.kt)
  * [`app/src/test/java/com/pulseloop/ring/RawPpgWearPrecheckTest.kt`](app/src/test/java/com/pulseloop/ring/RawPpgWearPrecheckTest.kt)
* **实机硬件探测结论（`Smart Ring 9676`，杰理 FW `1.18`）：**
  * 实机蓝牙抓包证实，该固件的 `03 2f` 点测仅依赖静态光反射强度（DC）做佩戴判断，缺乏真实心跳交流波（AC）校验——将戒指置于木桌或无生命物体上，固件仍可能输出假 `99%` 血氧 + `SUCCESS`，或每秒机械 `+1 bpm` 的假心率递增（`47 → 62 bpm`）；定时历史记录（`05 18`）中的血氧为心率查表推导，血压为与心率强相关的经验估算。
  * 并发探测 `03 0b 02 04` + `03 2f 01 02` 证实：`06 0f` 波形帧始终写死 `sampleType = 0x05`（绿光 + 红外），即使血氧红光点亮（绿光通道归零）也**不会**在蓝牙层暴露红光原始 ADC 波形。
* **App 端优化方案：**
  * **`RawPpgWearPrecheck`：** 在发起 `03 2f 01 02`（血氧）前先短暂开启 `03 0b 02 04`（25 Hz 绿光 + 红外），同时验证 `SQI >= 0.85`、至少 2 个有效跳变过滤心拍、心率在 `40–220 bpm` 且带通绿光交流峰峰值 `>= 15.0`。未佩戴或置于桌面/物体上时直接拦截并提示未佩戴，杜绝写入假 `99%`；若其他型号戒指明确拒绝 `03 0b` 则自动跳过（`SKIPPED`）保持兼容。
  * 在连接支持 Raw PPG 的 YCBT 戒指时，体征页精简为 **Raw PPG 原始波形测量**（真实心率 + RMSSD / SDNN）与经过活体预检的 **血氧** 按钮，隐藏不可靠的固件心率与血压/HRV 按钮（非 YCBT 戒指家族保持原有按钮不变）。

### 8. iOS 风格居中固定选择框身体指标滚轮
* **文件：**
  * [`app/src/main/java/com/pulseloop/ui/onboarding/Editors.kt`](app/src/main/java/com/pulseloop/ui/onboarding/Editors.kt)
  * [`app/src/test/java/com/pulseloop/ui/onboarding/BodyMetricWheelMathTest.kt`](app/src/test/java/com/pulseloop/ui/onboarding/BodyMetricWheelMathTest.kt)
* 将个人身体指标（年龄、身高、体重）改造为 iOS 风格居中固定高亮选择框 + 吸附滚动数字滚轮，提升单手微调手感。

---

## 代码目录结构

```text
app/src/main/java/com/pulseloop/
├── AppServices.kt                  # 进程级 BLE、同步、运动管理与 RawPpgStreamController
├── coach/                          # AI Coach 编排、多模型客户端与 CoachLanguage
├── data/                           # Room 实体、DAO、迁移与备份恢复
├── diagnostics/                    # DiagnosticsSubscriber（过滤 06 0f）与 DiagnosticsRedactor
├── health/                         # Health Connect 导出
├── mqtt/                           # MqttDiscovery、MqttExporter、MqttLivePublisher（PPG 遥测）
├── ring/                           # BLE 驱动、YCBT 协议栈、PpgDspEngine、RawPpgStreamController、RawPpgSpotSettler、RawPpgWearPrecheck
├── service/                        # RingSyncCoordinator、EventPersistenceSubscriber、LiveWorkoutManager
├── ui/onboarding/                  # 引导与 iOS 风格身体指标滚轮选择器（Editors.kt）
├── ui/screens/                     # Compose 页面、RawPpgSpotDialog 与 MeasurementModal
└── util/                           # L10n、LocaleFormats
```

---

## 快速开始与构建测试

### 环境要求
* **Android Studio**（支持 AGP `8.9.1` 的现代版本）
* **JDK 17+**（项目编译目标为 Java 17）
* **Android SDK**（`compileSdk = 36`，`targetSdk = 35`，`minSdk = 26`）

### 构建与单元测试命令

运行全部 JVM 单元测试（共 `1,802` 个通过 / `1,805` 个总计，其中 `3` 个跳过）：
```bash
./gradlew :app:testDebugUnitTest
```
（Windows PowerShell / CMD 下可使用 `.\gradlew.bat :app:testDebugUnitTest`）

构建 Debug APK：
```bash
./gradlew :app:assembleDebug
```
（Windows PowerShell / CMD 下可使用 `.\gradlew.bat :app:assembleDebug`）

> **关于 `local.properties`：** 本地 Android SDK 路径（`sdk.dir=...`）以及可选的 Strava OAuth / Release 签名配置请放在 `local.properties` 中（该文件已被 `.gitignore` 忽略，不会纳入版本控制）。

---

## 致谢与开源声明

* 致谢上游开源项目 **[PulseLoop Android](https://github.com/foureight84/PulseLoopAndroid)** 及 Saksham Bhutani 的 **[PulseLoop iOS](https://github.com/saksham2001/PulseLoopiOS)**，本项目沿用 [Creative Commons Attribution 4.0 International (CC BY 4.0)](LICENSE) 开源协议。
* **非医疗声明：** 本项目及其产出的 DSP 指标（心率、RMSSD、SDNN、SQI 与趋势分析）仅供个人科研探索与日常健康趋势参考，不构成任何医疗诊断依据，亦不可替代专业医疗检查与医生建议。
