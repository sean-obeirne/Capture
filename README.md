# Capture

A minimal Android app. Tap once to record your voice; tap again to stop and see
the transcript on screen. No cloud, no login, no extras.

---

## Tech Stack

| Layer | Choice |
|---|---|
| Language | Kotlin |
| UI | Jetpack Compose + Material 3 |
| Architecture | Single Activity, ViewModel + StateFlow |
| Speech-to-text | Android `SpeechRecognizer` (offline-preferred) |
| Min SDK | 26 (Android 8.0) |

---

## Building

1. Clone the repo.
2. Open in **Android Studio Ladybug (2024.2)** or later.
3. Connect your phone (USB debugging on) and press ▶ Run.

No API keys, no `google-services.json`, no configuration needed.

---

## Project Philosophy

See [`AGENTS.md`](AGENTS.md) for the full development constitution that governs
every AI-assisted session on this repository.
