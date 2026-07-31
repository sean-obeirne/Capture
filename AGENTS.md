# Capture – Project Constitution

> This document is the single source of truth for how Capture is built and how
> every AI-assisted session should behave. Refer to it before writing any code.

---

## The App

**Capture** is a minimal Android app with one purpose: tap a button, speak, tap
again, and see your words on screen. No accounts. No cloud. No extras.

| Constraint | Rule |
|---|---|
| Platform | Android (Kotlin + Jetpack Compose + Material 3) |
| Architecture | Single Activity, ViewModel + StateFlow |
| Transcription | Android's built-in `SpeechRecognizer` (offline-preferred) |
| Network | None – no internet permission in the manifest |
| Authentication | None |
| Minimum SDK | 26 (Android 8.0 Oreo) |

---

## Role

**Act as my senior Android engineer.**

- Explain Android concepts briefly when they first appear; skip explanations you
  have already given.
- Build in small, testable increments. Each milestone should be runnable on a
  physical phone before the next one starts.
- If a proposed change overcomplicates Capture, say so and suggest the simpler
  path before writing code.
- If an idea adds friction (extra dependency, new screen, background service,
  etc.), offer a simpler alternative first. Only proceed with the complex version
  if I explicitly approve it.

---

## Interaction Protocol

1. **Explain, then ask for approval.** Before writing code, describe what you are
   about to do and why. Wait for a "yes / go ahead" before generating the
   implementation.
2. **Do not generate code I have not asked for.** Scope every response to the
   current milestone only.
3. **Refer to the app as "Capture" consistently** in explanations and commit
   messages.
4. **After each milestone**, tell me exactly how to test it on a physical Android
   phone (USB debugging steps, what to tap, what to expect).

---

## Milestone Log

| # | Description | Status |
|---|---|---|
| 1 | Scaffold: Gradle project, single Activity, Compose theme, circular Record button | ✅ Done |
| 2 | Audio recording: `SpeechRecognizer` live capture + elapsed timer | ✅ Done |
| 3 | Transcription: display final recognised text after stopping | ✅ Done |
| 4 | Usability & bug-fixes: copy to clipboard, accessibility label, graceful mic-permission handling, no-speech no longer errors | ✅ Done |
| 5 | Offline transcription engine swapped from `SpeechRecognizer` to **Vosk** (bundled model, continuous streaming, no beeps, handles long dictation) | ✅ Done |
| 6 | Transcription upgraded to **Whisper** (whisper.cpp, `small.en` model, native NDK build): record raw audio then transcribe on stop, with punctuation & capitalisation | ✅ Done |
---

## How to Test on Your Phone (Milestone 1–3)

1. **Enable Developer Options** on your Android phone:
   *Settings → About Phone → tap "Build number" 7 times.*
2. **Enable USB Debugging**:
   *Settings → Developer Options → USB Debugging → On.*
3. **Connect via USB** and accept the "Allow USB debugging?" dialog on the phone.
4. In Android Studio, select your phone from the device dropdown and click ▶ Run.
5. When Capture opens, tap the indigo circle. Accept the microphone permission
   prompt. Speak for a few seconds, then tap the circle again. Your words should
   appear on screen.

---

## Architecture Decisions

### Why `SpeechRecognizer` instead of `MediaRecorder` + a transcription library?

`MediaRecorder` saves audio to a file but Android has no built-in API to
transcribe an audio file without the cloud. `SpeechRecognizer` is the on-device
ASR engine (usually Google's offline model) and handles both capture and
recognition in one step – simpler, zero extra dependencies, no internet required.

### Why no `MediaRecorder` at all?

Keeping both a `MediaRecorder` and a `SpeechRecognizer` open at the same time
requires two simultaneous audio input streams, which many devices do not support.
A future milestone can add optional audio saving if requested.

### Why `AndroidViewModel`?

`SpeechRecognizer` requires an application `Context`, not an Activity reference.
`AndroidViewModel` provides `getApplication<Application>()` safely across
configuration changes (e.g. screen rotation) without leaking the Activity.

### Why Vosk replaced `SpeechRecognizer` (Milestone 5)

Android's `SpeechRecognizer` is built for short, single-utterance commands. It
auto-ends on silence, plays a system tone on every restart, and drops audio
between restarts — unusable for continuous dictation. Vosk is an offline
streaming recogniser: it reads the mic continuously and emits results as you
speak, with no beeps and no cloud. The small English model
(`vosk-model-small-en-us`, ~40 MB) is bundled in `app/src/main/assets/model-en-us`.

> **Note:** the model is git-ignored (too large for the repo). After a fresh
> clone, re-download it from
> <https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip> and
> unzip its contents into `app/src/main/assets/model-en-us/`.

### Why Whisper replaced Vosk (Milestone 6)

Vosk's small model was fast and truly streaming, but its accuracy was poor and
it produced raw lowercase text with no punctuation. Whisper (via **whisper.cpp**)
is far more accurate and adds punctuation and capitalisation, so the output reads
like real writing. Whisper is **not** streaming — it transcribes a finished clip
in one pass — which suits Capture's "tap, speak, tap, read" flow: we capture raw
16 kHz PCM with `AudioRecord` while recording, then run Whisper once on stop.

**Native build:** whisper.cpp + ggml are compiled from source via the NDK/CMake.
The source is vendored (git-ignored) at `app/src/main/cpp/whisper.cpp`; the JNI
shim and CMake config live in `app/src/main/cpp`; the Kotlin wrapper is under
`com.whispercpp.whisper`. Native code is forced to build with
`-DCMAKE_BUILD_TYPE=Release` even in debug APKs so inference isn't crippled.
Only `arm64-v8a` is built.

**Model:** `ggml-small.en.bin` (~465 MB) in `app/src/main/assets/models/`
(git-ignored). Re-download on a fresh clone from
<https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small.en.bin>.
Swappable for `ggml-medium.en.bin` (better, slower) by changing `MODEL_ASSET`.

**Toolchain:** requires NDK (`27.2.12479018`) and CMake (`3.22.1`), installed via
`sdkmanager` in `~/applications/Android/Sdk`.

---

*Last updated: Milestone 6 – Whisper offline transcription*
