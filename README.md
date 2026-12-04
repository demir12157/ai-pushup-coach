# AI Pushup Coach (ŞınavKoç) — Native Android

A **100% Native Android** AI pushup counter and real-time form coach built with **Kotlin**, **Jetpack Compose (Material 3)**, **CameraX**, and **Google MediaPipe Pose Landmarker** — zero WebView, zero JavaScript, zero Electron.

## Features

- **On-Device Gallery Video Analysis (`v2.1.0`, inspired by skils.app):**
  - **100% Private On-Device AI:** Pick any recorded pushup video (up to 60s) via the Android Photo Picker — videos never leave your device and no camera permission is required
  - **Frame-by-Frame Skeleton Replay:** Runs MediaPipe `RunningMode.VIDEO` with GPU acceleration + automatic CPU fallback, rendering per-segment skeleton overlays, joint angles, and ideal plank guidelines over a scrubbable replay viewer (`0.5x` / `1.0x` speed & frame stepping)
  - **Rep Timeline & Form Breakdown:** Interactive rep marker timeline, per-rep form score, minimum elbow depth, tempo metrics, form mistake recommendations, and one-tap save into your workout history
- **Isometric Hold Mode — High Plank & Dip Hold (`v2.1.0`, inspired by skils.app):**
  - **Form-Gated Stopwatch:** Timer ticks **only** while your posture and elbow angle remain valid (`≥ 145°` arms for **High Plank**, `≤ 115°` arms for **Dip Hold**), pausing automatically on hip sag, hip pike, or broken arm angle
  - **Live Form-Lock HUD & Milestones:** Animated form-lock ring, digital `MM:SS.t` stopwatch, customizable hold targets (`Free`, `15s`, `30s`, `45s`, `60s`), dashed ideal plank guide, and Turkish voice milestone callouts (`10s` to `120s`)
  - **Hold PRs & History:** Tracks stability %, form score, average angles, and best High Plank & Dip Hold personal records in Progress
- **Pro-Grade AI Pose & Skeleton Engine (`v2.0.0`):**
  - **MediaPipe Pose Landmarker FULL** model (bundled offline inside the APK) with GPU acceleration + automatic CPU fallback
  - **Zero-Lag Pipeline:** Hardware row-stride-safe CameraX capture, 3-slot reusable bitmap ring buffer, `isProcessing` backpressure gate, and matched 4:3 FOV parity between Preview and ImageAnalysis for sub-pixel skeleton lock
  - **1€ (One-Euro) Adaptive Filtering:** Dual 2D + 3D `worldLandmarks` smoothing with occlusion teleport guard
  - **Multi-Signal Sensor Fusion:** Fuses 3D elbow flexion + scale-invariant vertical arm compression so pushups count reliably from **Front, Diagonal, or Side** camera angles
  - **Per-Segment Visual Coaching:** Independent arm & spine coloring, curved elbow flexion arcs, live joint angle pills, and a dashed ideal plank guideline when hips sag or pike
- **6 Pushup Variations:** Standard, Wide, Diamond, Knee, Incline, and Decline — each with tailored thresholds, muscle targets, and form checklists.
- **Strict Real-Time Form Coaching:** Detects hip sag, high hips (piking), shallow depth, head drop, and fast tempo; rejects broken-form (RED) reps with instant Turkish voice + on-screen coaching.
- **Hardware IMU Anti-Shake:** Uses Android gyroscope + accelerometer to block false reps if the phone is physically moved or shaken.
- **Progress Analytics:** Daily goal tracker, streak counter, 7-day bar chart, most frequent form mistakes, High Plank & Dip Hold PR cards, workout & hold history, and post-workout form score reports.

## Download

Grab the latest signed Android APK from the [Releases](https://github.com/demir12157/ai-pushup-coach/releases) page.

## Build from Source

1. Download the MediaPipe FULL model into `app/src/main/assets/pose_landmarker_full.task`:
   ```bash
   mkdir -p app/src/main/assets
   curl -L -o app/src/main/assets/pose_landmarker_full.task \
     https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_full/float16/1/pose_landmarker_full.task
   ```
2. Open in Android Studio or run:
   ```bash
   gradle test assembleRelease
   ```

## Tech Stack

- **Language & UI:** Kotlin + Jetpack Compose (Material 3)
- **Camera:** AndroidX CameraX (front & back camera switching)
- **AI Pose Detection:** Google MediaPipe Tasks Vision (`0.10.14`, offline bundled model)
- **Voice Coach:** Native Android `TextToSpeech` + `ToneGenerator`
