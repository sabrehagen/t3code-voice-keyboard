#!/usr/bin/env python3
"""
t3-voice-hook-bridge: Generic HTTP bridge for local transcript post-processing hooks.

Lets T3 Voice Keyboard (or any HTTP client) pipe transcribed text through one or more
local executable scripts (such as Handy's `~/.local/share/com.pais.handy/hooks/transcription`)
in order, without modifying T3Code itself.

Examples:
    # Run Handy's transcription hook on Tailscale/LAN:
    ./t3-voice-hook-bridge.py \
        --host 0.0.0.0 \
        --port 3884 \
        --token "$T3_HOOK_TOKEN" \
        --hook ~/.local/share/com.pais.handy/hooks/transcription

    # Chain multiple hooks in order (stdin->stdout and $1->stdout):
    ./t3-voice-hook-bridge.py \
        --hook ~/.local/share/com.pais.handy/hooks/transcription \
        --hook ./examples/lowercase-sentences.sh
"""

from __future__ import annotations

import argparse
import hmac
import json
import os
import subprocess
import sys
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import List, Optional, Tuple


@dataclass(frozen=True)
class HookSpec:
    path: str
    mode: str  # "stdin" or "arg"
    name: str


def resolve_hook(raw_path: str, mode: str) -> HookSpec:
    expanded = os.path.expanduser(raw_path)
    resolved = str(Path(expanded).resolve())
    if not os.path.isfile(resolved):
        raise FileNotFoundError(f"Hook script not found: {resolved}")
    if not os.access(resolved, os.X_OK):
        raise PermissionError(f"Hook script is not executable: {resolved}")
    return HookSpec(path=resolved, mode=mode, name=Path(resolved).name)


def run_hook_chain(
    text: str,
    hooks: List[HookSpec],
    timeout_seconds: float = 5.0,
    metadata: Optional[dict] = None,
) -> Tuple[str, List[str]]:
    current = text
    applied: List[str] = []

    env = os.environ.copy()
    if metadata:
        for key, env_key in (
            ("language", "T3_VOICE_LANGUAGE"),
            ("serverLabel", "T3_VOICE_SERVER_LABEL"),
            ("targetPackage", "T3_VOICE_TARGET_PACKAGE"),
            ("rawText", "T3_VOICE_RAW_TEXT"),
        ):
            value = metadata.get(key)
            if isinstance(value, str):
                env[env_key] = value

    for hook in hooks:
        if hook.mode == "arg":
            proc = subprocess.run(
                [hook.path, current],
                capture_output=True,
                text=True,
                timeout=timeout_seconds,
                env=env,
                check=False,
            )
        else:
            proc = subprocess.run(
                [hook.path],
                input=current,
                capture_output=True,
                text=True,
                timeout=timeout_seconds,
                env=env,
                check=False,
            )

        if proc.returncode != 0:
            stderr = proc.stderr.strip()
            detail = f": {stderr}" if stderr else ""
            raise RuntimeError(f"Hook '{hook.name}' exited with status {proc.returncode}{detail}")

        current = proc.stdout
        applied.append(hook.name)

    return current, applied


def make_handler(
    hooks: List[HookSpec],
    token: Optional[str],
    timeout_seconds: float,
    max_body_bytes: int = 256 * 1024,
):
    class HookBridgeHandler(BaseHTTPRequestHandler):
        def log_message(self, fmt: str, *args) -> None:
            sys.stderr.write(f"[hook-bridge] {self.address_string()} - {fmt % args}\n")

        def _check_auth(self) -> bool:
            if not token:
                return True
            header = self.headers.get("Authorization", "")
            expected = f"Bearer {token}"
            if hmac.compare_digest(header, expected):
                return True
            self._send_json(401, {"error": "Unauthorized"})
            return False

        def _send_json(self, status: int, payload: dict) -> None:
            body = json.dumps(payload).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self) -> None:
            if self.path == "/health":
                if not self._check_auth():
                    return
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "hooks": [{"name": h.name, "mode": h.mode} for h in hooks],
                    },
                )
                return
            self._send_json(404, {"error": "Not found"})

        def do_POST(self) -> None:
            if self.path != "/post-process":
                self._send_json(404, {"error": "Not found"})
                return
            if not self._check_auth():
                return

            try:
                content_length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                self._send_json(400, {"error": "Invalid Content-Length"})
                return

            if content_length < 0 or content_length > max_body_bytes:
                self._send_json(413, {"error": "Payload too large"})
                return

            raw = self.rfile.read(content_length)
            content_type = self.headers.get("Content-Type", "").lower()

            metadata = {}
            if "application/json" in content_type or raw.lstrip().startswith(b"{"):
                try:
                    data = json.loads(raw.decode("utf-8"))
                    if not isinstance(data, dict) or not isinstance(data.get("text"), str):
                        self._send_json(400, {"error": "JSON body must contain string field 'text'"})
                        return
                    text = data["text"]
                    metadata = data
                except (UnicodeDecodeError, json.JSONDecodeError):
                    self._send_json(400, {"error": "Invalid JSON body"})
                    return
            else:
                try:
                    text = raw.decode("utf-8")
                except UnicodeDecodeError:
                    self._send_json(400, {"error": "Invalid UTF-8 text body"})
                    return

            try:
                processed, applied = run_hook_chain(
                    text=text,
                    hooks=hooks,
                    timeout_seconds=timeout_seconds,
                    metadata=metadata,
                )
            except subprocess.TimeoutExpired:
                self._send_json(504, {"error": "Post-processing hook timed out"})
                return
            except Exception as exc:
                self._send_json(500, {"error": str(exc)})
                return

            self._send_json(200, {"text": processed, "appliedHooks": applied})

    return HookBridgeHandler


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Generic HTTP post-processing hook bridge for T3 Voice Keyboard.",
    )
    parser.add_argument(
        "--host",
        default=os.environ.get("T3_HOOK_BRIDGE_HOST", "127.0.0.1"),
        help="Address to bind (default: 127.0.0.1, use Tailscale IP or 0.0.0.0 for phone access).",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=int(os.environ.get("T3_HOOK_BRIDGE_PORT", "3884")),
        help="Port to listen on (default: 3884).",
    )
    parser.add_argument(
        "--token",
        default=os.environ.get("T3_HOOK_BRIDGE_TOKEN", ""),
        help="Optional Bearer token required on requests (or set T3_HOOK_BRIDGE_TOKEN).",
    )
    parser.add_argument(
        "--timeout",
        type=float,
        default=5.0,
        help="Per-hook execution timeout in seconds (default: 5.0).",
    )
    parser.add_argument(
        "--hook",
        action="append",
        default=[],
        help="Executable script that reads transcript from stdin and writes transformed text to stdout. Repeatable.",
    )
    parser.add_argument(
        "--hook-arg",
        action="append",
        default=[],
        help="Executable script that receives transcript as $1 and writes transformed text to stdout. Repeatable.",
    )
    return parser.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)

    hooks: List[HookSpec] = []
    # Preserve exact CLI order if both --hook and --hook-arg are used.
    raw_argv = argv if argv is not None else sys.argv[1:]
    idx = 0
    ordered_specs: List[Tuple[str, str]] = []
    while idx < len(raw_argv):
        arg = raw_argv[idx]
        if arg == "--hook" and idx + 1 < len(raw_argv):
            ordered_specs.append((raw_argv[idx + 1], "stdin"))
            idx += 2
        elif arg.startswith("--hook="):
            ordered_specs.append((arg.split("=", 1)[1], "stdin"))
            idx += 1
        elif arg == "--hook-arg" and idx + 1 < len(raw_argv):
            ordered_specs.append((raw_argv[idx + 1], "arg"))
            idx += 2
        elif arg.startswith("--hook-arg="):
            ordered_specs.append((arg.split("=", 1)[1], "arg"))
            idx += 1
        else:
            idx += 1

    if not ordered_specs:
        env_hooks = os.environ.get("T3_HOOK_BRIDGE_HOOKS", "").strip()
        if env_hooks:
            for item in env_hooks.split(":"):
                if item.strip():
                    ordered_specs.append((item.strip(), "stdin"))

    if not ordered_specs:
        sys.stderr.write("Error: provide at least one --hook or --hook-arg executable (or T3_HOOK_BRIDGE_HOOKS).\n")
        return 2

    for raw_path, mode in ordered_specs:
        hooks.append(resolve_hook(raw_path, mode))

    token = args.token.strip() or None
    handler_cls = make_handler(hooks=hooks, token=token, timeout_seconds=args.timeout)
    server = ThreadingHTTPServer((args.host, args.port), handler_cls)
    hook_summary = ", ".join(f"{h.name}({h.mode})" for h in hooks)
    auth_mode = "Bearer token required" if token else "no auth (bind to loopback/Tailscale only)"
    print(f"t3-voice-hook-bridge listening on http://{args.host}:{args.port}/post-process")
    print(f"  hooks: {hook_summary}")
    print(f"  auth:  {auth_mode}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down t3-voice-hook-bridge.")
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
