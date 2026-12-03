English | [简体中文](README.zh-CN.md) | [Русский](README.ru.md)

# PulseLoopInstant

> ⚠️ **Disclaimer:** This software is provided as-is and is **not** a medical application. Smart rings are not medical devices. The PPG DSP metrics, HRV estimates, and health summaries produced by this app are intended solely for personal research and wellness trend tracking and do **not** constitute medical diagnosis or clinical advice. Always consult a qualified healthcare professional for medical concerns.

<p align="center">
  <a href="docs/images/thumbnail.png">
    <img src="docs/images/thumbnail.png" alt="PulseLoopInstant">
  </a>
</p>

## Overview

**PulseLoopInstant** is an enhanced Android fork of the open-source [PulseLoop Android](https://github.com/foureight84/PulseLoopAndroid) companion app (ported from [PulseLoop iOS](https://github.com/saksham2001/PulseLoopiOS)). Focusing on **Yucheng YCBT / SmartHealth** smart rings (such as **Smart Ring 9676**), this project unlocks **25 Hz dual-channel raw PPG (`Green + IR`) waveform streaming**, **on-device real-time DSP signal processing**, **high-precision beat-by-beat HRV (`RMSSD` / `SDNN`)**, **adaptive workout heart-rate fusion**, **real-time MQTT telemetry**, and **complete Simplified Chinese (`zh-CN`) localization**.

Like upstream PulseLoop, it connects directly to your ring over BLE with no vendor cloud or account required, storing all data locally in Room while supporting multi-platform ring families (56ff/Jring, YCBT/SmartHealth, Colmi/Yawell QRing, CRP, LuckRing, and RWfit).

---

## Key Features & Architecture

### 1. Historical HRV (`sdnn`) Decoding Fix
* **File:** [`app/src/main/java/com/pulseloop/ring/YCBTHealthRecords.kt`](app/src/main/java/com/pulseloop/ring/YCBTHealthRecords.kt)
* Fixes `YCBTHealthRecords.bodyData` (query `0x33` / `0x34`, 28-byte body-data records) to prioritize reading millisecond-resolution `sdnn` (`u16` at byte offset `14..15`) instead of the legacy `0–10` composite score at offset `6..7`, while preserving fallback compatibility for older firmware revisions.

### 2. YCBT Multi-Channel PPG Protocol Extension
* **Files:**
  * [`app/src/main/java/com/pulseloop/ring/YCBTProtocol.kt`](app/src/main/java/com/pulseloop/ring/YCBTProtocol.kt)
  * [`app/src/main/java/com/pulseloop/ring/YCBTEncoder.kt`](app/src/main/java/com/pulseloop/ring/YCBTEncoder.kt)
  * [`app/src/main/java/com/pulseloop/ring/YCBTDecoder.kt`](app/src/main/java/com/pulseloop/ring/YCBTDecoder.kt)
  * [`app/src/main/java/com/pulseloop/ring/RingDecodedEvent.kt`](app/src/main/java/com/pulseloop/ring/RingDecodedEvent.kt)
* Adds `03 0b` (`appControlWave` via `YCBTWaveControl.startMulPpg()` / `stopMulPpg()` and `YCBTEncoder.mulPpgStart()` / `mulPpgStop()`) to control raw optical sensor streaming (`TYPE_MUL_PPG = 0x04`).
* Decodes `06 0f` (`Real_UploadMulPhotoelectricWaveform` in `YCBTDecoder.decodeMulPpg`) into `RingDecodedEvent.MulPpgWaveform`, extracting `sampleType`, 8-bit `seq` counter, and 25 Hz dual-channel 32-bit little-endian (`Green + IR`, plus optional `Red`) ADC samples.

### 3. Pure-Kotlin On-Device Real-Time PPG DSP Engine
* **File:** [`app/src/main/java/com/pulseloop/ring/PpgDspEngine.kt`](app/src/main/java/com/pulseloop/ring/PpgDspEngine.kt)
* Zero Android framework dependencies (`kotlin.math` only), fully unit-tested against live captured `06 0f` frames in [`PpgDspEngineTest.kt`](app/src/test/java/com/pulseloop/ring/PpgDspEngineTest.kt):
  * **Causal 3rd-order Butterworth SOS Biquad bandpass filter** (`0.5–3.5 Hz` @ `25 Hz`, 3-section Direct Form II Transposed cascade) with per-segment DC steady-state initialization (`initSteadyState`) and `1.5 s` (`38`-sample) startup transient discard.
  * **8-bit `seq` logical sample clock & automatic packet-drop segmentation:** detects gaps in wrapping 8-bit `seq`, advances the logical sample index, splits `segmentId` / `runId`, and resets IIR filters so cross-gap intervals never produce spurious beats.
  * **4 s sliding-window (`1 s` step) SQI motion-artifact gating:** computes Green–IR AC Pearson correlation (`sqiThreshold = 0.85`); windows with `SQI < 0.85` mask their samples as motion artifacts.
  * **Artifact-resistant peak detection & sub-sample interpolation:** `+Green BP` systolic crest detection with a `min(localStd, localIqr * 0.58)` prominence floor (preventing high-amplitude in-phase bursts from blinding subsequent quiet beats), 3-point parabolic sub-sample interpolation (eliminating `40 ms` quantization steps at `25 Hz`), and physiological IBI filtering (`350–1500 ms`, rejecting `> 20%` jumps guarded by a 5-beat local neighbor median).
  * **Bounded sliding buffers:** caps retained segment samples, beats, SQI windows, rejected IBIs, and the 5-second (`125`-sample) live waveform queue for constant-memory continuous operation.

### 4. Reference-Counted Stream Controller & Diagnostics Privacy
* **Files:**
  * [`app/src/main/java/com/pulseloop/ring/RawPpgStreamController.kt`](app/src/main/java/com/pulseloop/ring/RawPpgStreamController.kt)
  * [`app/src/main/java/com/pulseloop/diagnostics/DiagnosticsSubscriber.kt`](app/src/main/java/com/pulseloop/diagnostics/DiagnosticsSubscriber.kt)
  * [`app/src/main/java/com/pulseloop/diagnostics/DiagnosticsRedactor.kt`](app/src/main/java/com/pulseloop/diagnostics/DiagnosticsRedactor.kt)
* **`RawPpgStreamController`** coordinates `TOKEN_WORKOUT`, `TOKEN_SPOT_MEASURE`, and `TOKEN_SPO2_WEAR_PRECHECK` via reference counting (`0 -> 1` sends `startMulPpg()`, `1 -> 0` sends `stopMulPpg()`), and automatically resets active consumers and DSP state on BLE disconnect without queuing commands onto a dead link.
* **`DiagnosticsSubscriber.shouldPersistRawPacket`** excludes high-frequency `MulPpgWaveform` (`06 0f`) packets from `raw_packets` so 25 Hz streaming does not evict normal command/control diagnostics from the 1,000-packet retention window.
* **`DiagnosticsRedactor`** includes `"mul_ppg_waveform"` in `HEALTH_KINDS` so raw optical payloads are masked in diagnostics exports.

### 5. Dual-Scenario Integration (30 s Spot Check UI + Workout / MQTT Fusion)
* **30 s Raw PPG Spot Check (Vitals Screen):**
  * [`app/src/main/java/com/pulseloop/ui/screens/RawPpgSpotDialog.kt`](app/src/main/java/com/pulseloop/ui/screens/RawPpgSpotDialog.kt)
  * [`app/src/main/java/com/pulseloop/ring/RawPpgSpotSettler.kt`](app/src/main/java/com/pulseloop/ring/RawPpgSpotSettler.kt)
  * [`app/src/main/java/com/pulseloop/ui/screens/Screens.kt`](app/src/main/java/com/pulseloop/ui/screens/Screens.kt)
  * Provides a `6 s` lock-in indicator, real-time `5 s` filtered Green BP waveform `Canvas`, red/green SQI motion banner, live interpolated HR / RMSSD / SDNN tiles with an in-app metric guide, and automatic settlement (`RawPpgSpotSettler`) into Room (`MeasurementEntity` with `sourceRaw = "raw_ppg"`, retaining the last clean locked snapshot even if late motion occurs).
* **Live Workout Fusion & MQTT Telemetry:**
  * [`app/src/main/java/com/pulseloop/service/LiveWorkoutManager.kt`](app/src/main/java/com/pulseloop/service/LiveWorkoutManager.kt)
  * [`app/src/main/java/com/pulseloop/mqtt/MqttLivePublisher.kt`](app/src/main/java/com/pulseloop/mqtt/MqttLivePublisher.kt)
  * [`app/src/main/java/com/pulseloop/mqtt/MqttExporter.kt`](app/src/main/java/com/pulseloop/mqtt/MqttExporter.kt)
  * [`app/src/main/java/com/pulseloop/mqtt/MqttDiscovery.kt`](app/src/main/java/com/pulseloop/mqtt/MqttDiscovery.kt)
  * `LiveWorkoutManager.selectWorkoutHeartRate` prefers filtered beat-by-beat PPG HR when `isStreaming && hasCleanSqi` (`SQI >= 0.85`), smoothly falling back to the ring's standard HR stream during lock-in or motion artifacts.
  * MQTT live publishing (`~5 s` throttle) and Home Assistant discovery expose `sqi`, `is_artifact`, `ppg_hr_bpm`, `ppg_rmssd_ms`, and `ppg_sdnn_ms`.

### 6. Complete Simplified Chinese (`zh-CN`) Localization
* **Files:**
  * [`app/src/main/res/values-zh-rCN/strings.xml`](app/src/main/res/values-zh-rCN/strings.xml)
  * [`app/src/main/java/com/pulseloop/util/LocaleFormats.kt`](app/src/main/java/com/pulseloop/util/LocaleFormats.kt)
  * [`app/src/main/java/com/pulseloop/coach/context/CoachLanguage.kt`](app/src/main/java/com/pulseloop/coach/context/CoachLanguage.kt)
* Full translation across dashboards, Raw PPG spot check UI, workout tracking, settings, calibration, notifications, and widgets; locale-aware Chinese date/24-hour formatting (`LocaleFormats`); and automatic `Simplified Chinese` output steering in `CoachLanguage` for AI Coach replies, summaries, and check-ins.

### 7. YCBT Live-Pulse SpO₂ Wear Pre-Check & Honest Vitals Controls
* **Files:**
  * [`app/src/main/java/com/pulseloop/ring/RawPpgWearPrecheck.kt`](app/src/main/java/com/pulseloop/ring/RawPpgWearPrecheck.kt)
  * [`app/src/main/java/com/pulseloop/service/RingSyncCoordinator.kt`](app/src/main/java/com/pulseloop/service/RingSyncCoordinator.kt)
  * [`app/src/main/java/com/pulseloop/ui/screens/Screens.kt`](app/src/main/java/com/pulseloop/ui/screens/Screens.kt)
  * [`app/src/main/java/com/pulseloop/ui/screens/MeasurementModal.kt`](app/src/main/java/com/pulseloop/ui/screens/MeasurementModal.kt)
  * [`app/src/test/java/com/pulseloop/ring/RawPpgWearPrecheckTest.kt`](app/src/test/java/com/pulseloop/ring/RawPpgWearPrecheckTest.kt)
* **Hardware Findings (`Smart Ring 9676`, JieLi FW `1.18`):**
  * Live BLE captures confirmed that the ring's firmware `03 2f` spot measurements validate wear using only static optical reflectance (DC) without checking for a real pulsatile AC waveform — resting the ring on a wooden desk or inanimate object can still produce a fake `99%` SpO₂ + `SUCCESS` or a synthetic `+1 bpm/s` heart-rate ramp (`47 → 62 bpm`). Periodic `05 18` SpO₂ is HR-lookup-derived and BP is HR-correlated estimation.
  * Concurrent `03 0b 02 04` + `03 2f 01 02` probing confirmed that `06 0f` always reports `sampleType = 0x05` (`Green + IR`) and never exposes the Red raw optical channel (Green drops to `0` while Red is active).
* **App-Side Mitigation:**
  * **`RawPpgWearPrecheck`** briefly acquires `03 0b 02 04` before `03 2f 01 02` (SpO₂) and requires a verified live pulse (`SQI >= 0.85`, `>= 2` jump-filtered beats, `HR` in `40–220 bpm`, bandpass AC peak-to-peak `>= 15.0`). Off-finger/desk tests fail cleanly with the not-worn prompt instead of saving fake `99%`; rings that explicitly reject `03 0b` fail open (`SKIPPED`).
  * On connected Raw-PPG-capable YCBT rings, the Vitals screen simplifies its spot controls to **Raw PPG** (verified optical HR + RMSSD / SDNN) and the wear-prechecked **SpO₂** button, hiding the unreliable firmware HR and BP/HRV buttons while leaving non-YCBT ring families unchanged.

### 8. iOS-Style Body Metrics Wheel Pickers
* **Files:**
  * [`app/src/main/java/com/pulseloop/ui/onboarding/Editors.kt`](app/src/main/java/com/pulseloop/ui/onboarding/Editors.kt)
  * [`app/src/test/java/com/pulseloop/ui/onboarding/BodyMetricWheelMathTest.kt`](app/src/test/java/com/pulseloop/ui/onboarding/BodyMetricWheelMathTest.kt)
* Replaces free-moving body-metric selectors (Age, Height, Weight) with iOS-style fixed-center selection frames and snapping scrollable number wheels.

---

## Project Structure

```text
app/src/main/java/com/pulseloop/
├── AppServices.kt                  # Process-scoped BLE, sync, workout, and RawPpgStreamController
├── coach/                          # AI Coach orchestration, multi-provider clients, CoachLanguage
├── data/                           # Room entities, DAOs, migrations, backup/restore
├── diagnostics/                    # DiagnosticsSubscriber (06 0f exclusion) & DiagnosticsRedactor
├── health/                         # Health Connect export
├── mqtt/                           # MqttDiscovery, MqttExporter, MqttLivePublisher (PPG telemetry)
├── ring/                           # BLE drivers, YCBT protocol, PpgDspEngine, RawPpgStreamController, RawPpgSpotSettler, RawPpgWearPrecheck
├── service/                        # RingSyncCoordinator, EventPersistenceSubscriber, LiveWorkoutManager
├── ui/onboarding/                  # Onboarding & iOS-style body-metric wheel pickers (Editors.kt)
├── ui/screens/                     # Compose screens, RawPpgSpotDialog & MeasurementModal
└── util/                           # L10n, LocaleFormats
```

---

## Build & Test

### Requirements
* **Android Studio** (Meerkat / Narwhal or newer with AGP `8.9.1` support)
* **JDK 17+** (`sourceCompatibility` / `targetCompatibility` = Java 17)
* **Android SDK** (`compileSdk = 36`, `targetSdk = 35`, `minSdk = 26`)

### Commands

Run all JVM unit tests (`1,802` passed / `1,805` total, `3` skipped):
```bash
./gradlew :app:testDebugUnitTest
```
*(Windows PowerShell/CMD: `.\gradlew.bat :app:testDebugUnitTest`)*

Build the debug APK:
```bash
./gradlew :app:assembleDebug
```
*(Windows PowerShell/CMD: `.\gradlew.bat :app:assembleDebug`)*

> **Note on `local.properties`:** Place your local Android SDK path (`sdk.dir=...`) and optional Strava OAuth / release signing properties in `local.properties` (already ignored by `.gitignore`).

---

## Acknowledgments & Disclaimer

* Built upon the open-source **[PulseLoop Android](https://github.com/foureight84/PulseLoopAndroid)** project and **[PulseLoop iOS](https://github.com/saksham2001/PulseLoopiOS)** by Saksham Bhutani, licensed under [Creative Commons Attribution 4.0 International (CC BY 4.0)](LICENSE).
* **Non-Medical Disclaimer:** This project and all DSP-derived metrics (HR, RMSSD, SDNN, SQI, and trend summaries) are provided for personal research, hardware experimentation, and wellness reference only. They are not validated for clinical use and do not replace professional medical advice or diagnosis.
