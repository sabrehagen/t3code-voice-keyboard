# T3 Voice Hook Bridge

A zero-dependency companion HTTP bridge that lets **T3 Voice Keyboard** run any local executable post-processing script(s) — including [Handy](https://github.com/cjpais/Handy)'s `hooks/transcription` — after the T3Code server transcribes your voice audio.

## Why?

T3Code handles fast speech-to-text (e.g., local Parakeet/Whisper or cloud providers) and optional LLM cleanup, while tools like Handy often have custom deterministic shell/Python hooks (like `~/.local/share/com.pais.handy/hooks/transcription` for spoken paths, CLI flags, and terminology).

`t3-voice-hook-bridge.py` exposes a generic `POST /post-process` endpoint that pipes transcripts through any list of local executables in order.

## Quick Start (with Handy)

```bash
chmod +x hook-bridge/t3-voice-hook-bridge.py

# Replace TOKEN with a random secret (e.g. `openssl rand -hex 24`)
./hook-bridge/t3-voice-hook-bridge.py \
  --host 0.0.0.0 \
  --port 3884 \
  --token "YOUR_SECRET_TOKEN" \
  --hook ~/.local/share/com.pais.handy/hooks/transcription
```

Then in **T3 Voice Keyboard** on Android:
1. Open **Settings → Post-Processing → External Hooks**
2. Tap **Add Hook**
3. Enter:
   - **Name**: `Handy Hook`
   - **URL**: `http://<your-tailscale-or-lan-ip>:3884/post-process`
   - **Bearer Token**: `YOUR_SECRET_TOKEN`
   - **Fail Open**: Enabled (if your machine's hook bridge is stopped, raw transcription still inserts cleanly)
4. Tap **Test Hook** to verify with sample input!

## Chaining Multiple Hooks

Pass `--hook` (stdin → stdout) or `--hook-arg` (`$1` → stdout) multiple times in the order you want them applied:

```bash
./hook-bridge/t3-voice-hook-bridge.py \
  --host 0.0.0.0 \
  --port 3884 \
  --token "YOUR_SECRET_TOKEN" \
  --hook ~/.local/share/com.pais.handy/hooks/transcription \
  --hook ./hook-bridge/examples/lowercase-sentences.sh
```

## HTTP Contract

Any custom service (Node, Go, n8n, Cloudflare Worker, etc.) can implement the same contract:

- **Request**: `POST /post-process` (`Content-Type: application/json`)
  ```json
  {
    "text": "current transcript text",
    "rawText": "original transcript before earlier hooks",
    "language": "auto",
    "serverLabel": "my-desktop",
    "targetPackage": "com.whatsapp",
    "stage": "post-transcribe"
  }
  ```
- **Response**: `200 OK`
  - JSON: `{ "text": "transformed transcript" }`
  - Or `text/plain`: raw transformed transcript string

Hook scripts also receive optional context environment variables:
- `T3_VOICE_LANGUAGE`
- `T3_VOICE_SERVER_LABEL`
- `T3_VOICE_TARGET_PACKAGE`
- `T3_VOICE_RAW_TEXT`

## Running as a systemd User Service

```bash
mkdir -p ~/.config/systemd/user
cp hook-bridge/t3-voice-hook-bridge.service ~/.config/systemd/user/
# Edit the token and paths in ~/.config/systemd/user/t3-voice-hook-bridge.service
systemctl --user daemon-reload
systemctl --user enable --now t3-voice-hook-bridge
```
