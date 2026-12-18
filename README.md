<p align="center">
  <img src="docs/images/hero-banner.jpg" alt="T3 Voice Keyboard — Standalone Android Voice IME for T3Code" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/sabrehagen/t3code-voice-keyboard/releases/latest">
    <img src="https://img.shields.io/github/v/release/sabrehagen/t3code-voice-keyboard?style=flat-square&color=18181B&labelColor=27272A&label=Download%20APK" alt="Latest Release" />
  </a>
  <a href="https://github.com/sabrehagen/t3code-voice-keyboard/actions/workflows/ci.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/sabrehagen/t3code-voice-keyboard/ci.yml?style=flat-square&labelColor=27272A&label=CI" alt="CI Status" />
  </a>
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-18181B?style=flat-square&labelColor=27272A" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Kotlin-Compose%20%2B%20IME-18181B?style=flat-square&labelColor=27272A" alt="Kotlin" />
</p>

**T3 Voice Keyboard** is a standalone Android keyboard (IME) that turns your existing **[T3Code](https://github.com/pingdotgg/t3code)** server into your personal system-wide speech-to-text backend.

Instead of relying on cloud keyboard dictation, dictate into **any Android app** — messages, notes, email, browsers, terminals — powered by the fast local models (like **Parakeet** or **Whisper**) or cloud speech providers already running on your T3Code machine.

<p align="center">
  <img src="docs/images/keyboard-preview.jpg" alt="T3 Voice Keyboard Android IME and Settings Preview" width="100%" />
</p>

---

## How It Works

```mermaid
flowchart LR
    A["Android Phone<br/>(Any App + T3 Voice Keyboard)"] -->|"16 kHz PCM16<br/>Live WebSocket /ws/voice<br/>or HTTP /api/voice/transcribe"| B["Your T3Code Server<br/>(Parakeet / Whisper / Cloud STT)"]
    B --> C{"Optional Post-Processing"}
    C -->|"1. Built-in"| D["T3Code LLM Cleanup<br/>/api/voice/post-process"]
    C -->|"2. Extensible"| E["External HTTP Hooks<br/>(Handy scripts, custom tools)"]
    C -->|"3. On-Device"| F["Local Regex & Case Rules"]
    D & E & F --> G["Clean Text Inserted<br/>Directly Into Active Field"]
```

---

## Quick Start (3 Minutes)

### 1. Download & Install the APK
Download the latest APK directly from **[GitHub Releases](https://github.com/sabrehagen/t3code-voice-keyboard/releases/latest)** on your Android phone and tap to install.

### 2. Pair with Your T3Code Server
1. In **T3Code** (Desktop or Web), open **Settings → Access / Pairing** and create a pairing link or QR code.
2. Open **T3 Voice Keyboard** on Android.
3. On the **Servers** tab, tap **Scan QR** (or paste your pairing URL / enter your Tailscale or LAN URL + pairing code) and tap **Pair & Connect Server**.

> **Tip:** If you connect over Tailscale (`https://your-machine.tailnet.ts.net`), T3 Voice Keyboard automatically pairs with RFC 9449 **DPoP** so your session renews silently in the background without re-pairing.

### 3. Enable the Keyboard
On the **Servers** tab's setup checklist:
1. Tap **Grant** for **Microphone permission**.
2. Tap **Open Settings** and toggle on **T3 Voice Keyboard**.
3. Tap **Switch Keyboard**, select **T3 Voice Keyboard**, and try dictating into the built-in test box!

---

## Features

| Capability | Details |
| --- | --- |
| **System-wide Android IME** | Native Classic Google Voice layout that works in every app. Supports both **tap-to-dictate** and **hold-to-talk** (>450 ms) with a smooth concentric voice-reactive halo. |
| **Live Streaming + Batch Fallback** | Streams 16 kHz mono PCM16 over `/ws/voice` when supported by the server's active model, and falls back transparently to `/api/voice/transcribe` (PCM16 or Float32) or `/api/voice/cloud/:provider/transcribe`. |
| **Fast Model Prewarming** | Opportunistically calls `POST /api/voice/models/prepare` when the keyboard opens so GPU/RAM models are warm before you speak. |
| **Ergonomic Controls** | Centered mic flanked by **Enter/Send** (left) and press-and-hold **Backspace** (right), compact `[ space ] [ , ] [ . ]` bar below with nav-bar inset clearance, plus **Undo** last dictation and **Retry** last recording on transient errors. |
| **Native T3Code Auth** | Supports QR codes, `t3code://pair` links, direct/hosted pairing URLs, manual host + code, Bearer tokens, and `unsafe-no-auth` servers. Keys and tokens are encrypted at rest via Android KeyStore AES-256-GCM. |
| **Multiple Environments** | Save multiple T3Code servers (home desktop, work Mac, VPS) and switch between them by tapping the server pill right on the keyboard. |
| **Extensible Post-Processing** | Chain T3Code's built-in LLM cleanup, external HTTP post-processing webhooks (including **Handy** scripts), and on-device regex/case rules. |

---

## Post-Processing & Custom Hooks (Handy, Scripts, Webhooks)

Already have custom voice post-processing scripts on your computer (such as [Handy](https://github.com/cjpais/Handy)'s `~/.local/share/com.pais.handy/hooks/transcription` for spoken paths, CLI flags, and terminology)?

T3 Voice Keyboard includes a composable **Post-Processing Pipeline** on the **Hooks** tab:

1. **T3Code Server LLM Cleanup** *(optional)* — calls `POST /api/voice/post-process` on your T3Code server.
2. **External HTTP Hooks** *(optional, ordered)* — sends `POST {"text": "...", "rawText": "...", "language": "...", "serverLabel": "...", "targetPackage": "..."}` to any HTTP(S) webhook with optional Bearer auth and **fail-open** support.
3. **On-Device Rules** *(optional)* — instant local find/replace or regex rules plus a **Lowercase sentence starts** toggle.

### Companion Hook Bridge (`hook-bridge/`)

This repository ships a zero-dependency Python 3 bridge ([`hook-bridge/t3-voice-hook-bridge.py`](hook-bridge/t3-voice-hook-bridge.py)) that wraps any local `stdin → stdout` or `$1 → stdout` executable script(s):

```bash
./hook-bridge/t3-voice-hook-bridge.py \
  --host 127.0.0.1 \
  --port 3884 \
  --token "YOUR_SECRET_TOKEN" \
  --hook ~/.local/share/com.pais.handy/hooks/transcription \
  --hook ./hook-bridge/examples/lowercase-sentences.sh
```

Expose it securely to your phone over Tailscale Serve (tailnet-only HTTPS):

```bash
tailscale serve --bg --https=3884 http://127.0.0.1:3884
```

Then add `https://<your-machine>.<tailnet>.ts.net:3884/post-process` + your token on the app's **Hooks** tab and tap **Run Hooks & Rules Test**. See [`hook-bridge/README.md`](hook-bridge/README.md) for systemd and custom webhook details.

---

## Building from Source

### Prerequisites
- JDK 17
- Android SDK (API 35)

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

Install via ADB:
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Run hook bridge tests:
```bash
python3 -m unittest discover -s hook-bridge -p "test_*.py" -v
```

---

## GitHub Actions CI & Releases

- **CI** ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)): Runs Python hook-bridge tests, Android JVM unit tests, and builds `app-debug.apk` on every push to `main` and pull request.
- **Release** ([`.github/workflows/release.yml`](.github/workflows/release.yml)): Runs on `v*` tag pushes (`git tag v1.0.0 && git push origin v1.0.0`) or manual workflow dispatch. Publishes:
  - `t3-voice-keyboard-<tag>-release.apk` *(when release signing secrets are configured)*
  - `t3-voice-keyboard-<tag>-debug.apk` *(always directly sideloadable)*
  - `t3-voice-hook-bridge-<tag>.tar.gz`
  - `SHA256SUMS.txt`

### Optional Release Signing Secrets

To publish release-signed APKs automatically from GitHub Actions, generate a keystore (`keytool -genkeypair -v -keystore release.keystore -alias t3voice -keyalg RSA -keysize 2048 -validity 10000`) and add these repository secrets:

- `ANDROID_KEYSTORE_BASE64` (`base64 -w0 release.keystore`)
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`
