#!/usr/bin/env python3
import importlib.util
import json
import os
import stat
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

MODULE_PATH = Path(__file__).resolve().with_name("t3-voice-hook-bridge.py")
spec = importlib.util.spec_from_file_location("t3_voice_hook_bridge", MODULE_PATH)
bridge = importlib.util.module_from_spec(spec)
assert spec.loader is not None
sys.modules[spec.name] = bridge
spec.loader.exec_module(bridge)


def write_script(directory: Path, name: str, content: str) -> Path:
    path = directory / name
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR)
    return path


class HookBridgeTests(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.TemporaryDirectory()
        self.root = Path(self.tmpdir.name)

    def tearDown(self):
        self.tmpdir.cleanup()

    def test_chains_stdin_and_arg_hooks_in_order(self):
        h1 = write_script(
            self.root,
            "h1.sh",
            "#!/bin/sh\nsed -E 's/clawd/Claude/gI; s/tilde slash/~/gI'\n",
        )
        h2 = write_script(
            self.root,
            "h2.sh",
            "#!/bin/sh\nprintf '[%s]' \"$1\"\n",
        )
        hooks = [
            bridge.resolve_hook(str(h1), "stdin"),
            bridge.resolve_hook(str(h2), "arg"),
        ]
        out, applied = bridge.run_hook_chain("ask clawd about tilde slash.config", hooks)
        self.assertEqual(out, "[ask Claude about ~.config]")
        self.assertEqual(applied, ["h1.sh", "h2.sh"])

    def test_http_server_auth_health_and_post_process(self):
        h1 = write_script(
            self.root,
            "uppercase.sh",
            "#!/bin/sh\ntr 'a-z' 'A-Z'\n",
        )
        hooks = [bridge.resolve_hook(str(h1), "stdin")]
        handler = bridge.make_handler(hooks=hooks, token="secret123", timeout_seconds=5.0)
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            # Unauthorized request fails with 401
            req_unauth = urllib.request.Request(f"http://127.0.0.1:{port}/health")
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(req_unauth)
            self.assertEqual(ctx.exception.code, 401)

            # Authorized health check succeeds
            req_health = urllib.request.Request(
                f"http://127.0.0.1:{port}/health",
                headers={"Authorization": "Bearer secret123"},
            )
            with urllib.request.urlopen(req_health) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                self.assertTrue(data["ok"])
                self.assertEqual(data["hooks"][0]["name"], "uppercase.sh")

            # Authorized post-process transforms JSON payload
            body = json.dumps({"text": "hello world", "rawText": "hello world"}).encode("utf-8")
            req_post = urllib.request.Request(
                f"http://127.0.0.1:{port}/post-process",
                data=body,
                headers={
                    "Authorization": "Bearer secret123",
                    "Content-Type": "application/json",
                },
                method="POST",
            )
            with urllib.request.urlopen(req_post) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                self.assertEqual(data["text"], "HELLO WORLD")
                self.assertEqual(data["appliedHooks"], ["uppercase.sh"])
        finally:
            server.shutdown()
            server.server_close()

    def test_works_with_handy_style_sed_hook(self):
        # Exact pattern style from Handy's hooks/transcription
        handy = write_script(
            self.root,
            "transcription",
            "#!/bin/sh\n"
            "exec sed -E 's/\\bclaw(e?)d\\b/Claude/gI; s/\\btail[[:blank:]]+scale\\b/tailscale/gI'\n",
        )
        hooks = [bridge.resolve_hook(str(handy), "stdin")]
        out, _ = bridge.run_hook_chain("clawd over tail scale", hooks)
        self.assertEqual(out, "Claude over tailscale")


if __name__ == "__main__":
    unittest.main()
