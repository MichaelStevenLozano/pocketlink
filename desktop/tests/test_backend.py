import asyncio
import json
import os
import socket
import struct
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import aiohttp

from pocketlink.backend import PocketLinkBackend
from pocketlink.config import Config, load_config
from pocketlink.protocol import FLAG_KEYFRAME, pack_audio, pack_video


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


class FakeAudioSink:
    def __init__(self):
        self.ready = True
        self.error = None
        self.written = bytearray()
        self.closed = False
        self.started = False

    def start(self):
        self.started = True
        self.ready = True
        return True

    def write_pcm(self, pcm: bytes):
        self.written.extend(pcm)

    def close(self):
        self.closed = True
        self.ready = False


class FakeVideoService:
    def __init__(self):
        self.test_sink = "prueba.jpg"
        self.device = "test:prueba.jpg"
        self.last_error = None
        self.running = False
        self.accepting = False
        self.started_rotations = []
        self.feeds = []
        self.stop_calls = 0
        self.callback = None

    @property
    def available(self):
        return True

    def set_error_callback(self, callback):
        self.callback = callback

    def detect(self, fallback=True):
        return True

    def description(self):
        return "prueba (prueba.jpg)"

    async def start(self, rotation=0):
        self.running = True
        self.accepting = False
        self.started_rotations.append(rotation)

    def feed(self, payload, keyframe=False):
        self.feeds.append((keyframe, payload))
        return True

    async def stop(self):
        self.stop_calls += 1
        self.running = False
        self.accepting = False


class FakeInjector:
    ready = True
    error = None

    def __init__(self):
        self.started = False
        self.stopped = False
        self.feed_calls = []
        self.finish_calls = []
        self.cancel_calls = 0

    def start(self):
        self.started = True

    def feed(self, text):
        self.feed_calls.append(text)

    def finish(self, text=None):
        self.finish_calls.append(text)

    def cancel(self):
        self.cancel_calls += 1

    def stop(self):
        self.stopped = True

    def backend_description(self):
        return "fake-injector"


async def wait_until(predicate, timeout=3.0, interval=0.02):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return True
        await asyncio.sleep(interval)
    return bool(predicate())


class BackendIntegrationTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        base = Path(self.tmp.name)
        self.env_patch = mock.patch.dict(
            os.environ,
            {
                "POCKETLINK_CONFIG_DIR": str(base / "config"),
                "POCKETLINK_RUNTIME_DIR": str(base / "run"),
                "POCKETLINK_NO_ADB": "1",
                "POCKETLINK_NO_DISCOVERY": "1",
                "POCKETLINK_NO_SHORTCUT": "1",
                "POCKETLINK_PORT": str(free_port()),
                "POCKETLINK_DISCOVERY_PORT": str(free_port()),
                "POCKETLINK_CONTROL_PORT": str(free_port()),
            },
            clear=False,
        )
        self.env_patch.start()
        self.cfg: Config = load_config()
        self.audio = FakeAudioSink()
        self.video = FakeVideoService()
        self.injector = FakeInjector()
        self.shortcut_status = {
            "supported": True,
            "installed": True,
            "binding": self.cfg.shortcut_binding,
            "binding_label": "Ctrl + Alt + M",
            "command": self.cfg.shortcut_command,
            "error": None,
        }
        self.shortcut_patch = mock.patch(
            "pocketlink.backend.shortcut.get_status", return_value=dict(self.shortcut_status)
        )
        self.shortcut_patch.start()
        self.backend = PocketLinkBackend(
            self.cfg,
            injector=self.injector,
            audio_sink=self.audio,
            video_service=self.video,
            enable_adb=False,
            enable_shortcut=False,
        )
        self.backend.start_thread()
        self.base_url = f"http://127.0.0.1:{self.cfg.control_port}"
        self.session = aiohttp.ClientSession()

    async def asyncTearDown(self):
        await self.session.close()
        self.backend.stop_thread()
        self.shortcut_patch.stop()
        self.env_patch.stop()
        self.tmp.cleanup()

    async def _connect(self):
        ws = await self.session.ws_connect(f"http://127.0.0.1:{self.cfg.port}/ws")
        await ws.send_json({"type": "hello", "token": "incorrecto", "device": "Mock Phone", "android": "12"})
        msg = await asyncio.wait_for(ws.receive_json(), 2)
        self.assertEqual(msg["type"], "pair_required")
        await ws.send_json({"type": "pair", "code": "000000"})
        msg = await asyncio.wait_for(ws.receive_json(), 2)
        self.assertEqual(msg["type"], "pair_failed")
        await ws.send_json({"type": "pair", "code": self.cfg.pair_code})
        paired = await asyncio.wait_for(ws.receive_json(), 2)
        self.assertEqual(paired["type"], "paired")
        self.assertEqual(paired["token"], self.cfg.auth_token)
        auth = await asyncio.wait_for(ws.receive_json(), 2)
        self.assertEqual(auth["type"], "auth_ok")
        self.assertEqual(auth["pc_name"], self.cfg.pc_name)
        self.assertTrue(auth["capabilities"]["camera_virtual"])
        return ws

    async def test_http_status_and_bad_actions(self):
        async with self.session.get(f"{self.base_url}/status") as resp:
            self.assertEqual(resp.status, 200)
            state = await resp.json()
        self.assertFalse(state["connection"]["connected"])
        self.assertTrue(state["sinks"]["audio"]["ready"])
        self.assertTrue(state["sinks"]["video"]["ready"])
        async with self.session.post(f"{self.base_url}/control", json={"action": "nope"}) as resp:
            self.assertEqual(resp.status, 409)
            body = await resp.json()
            self.assertFalse(body["ok"])

    async def test_pairing_media_commands_and_dictation(self):
        ws = await self._connect()

        # Estado del teléfono -> servidor
        await ws.send_json({"type": "status", "mic": False, "camera": False, "camera_lens": "back", "camera_quality": "hd"})
        await ws.send_json({"type": "audio_start"})
        pcm = struct.pack("<960h", *([500] * 960))
        await ws.send_bytes(pack_audio(7, pcm))
        self.assertTrue(await wait_until(lambda: self.backend.snapshot()["stats"]["audio_packets"] == 1))
        self.assertEqual(bytes(self.audio.written), pcm)
        snap = self.backend.snapshot()
        self.assertTrue(snap["modes"]["mic"])
        self.assertEqual(snap["stats"]["audio_seconds"], 0.02)

        # Vídeo: los P-frames previos al primer keyframe se descartan.
        await ws.send_json({"type": "video_start", "width": 1280, "height": 720, "rotation": 90, "quality": "hd"})
        self.assertTrue(await wait_until(lambda: self.video.running))
        self.assertEqual(self.video.started_rotations[-1], 90)
        await ws.send_bytes(pack_video(0, 1, b"pframe-antes"))
        await ws.send_bytes(pack_video(FLAG_KEYFRAME, 2, b"keyframe"))
        await ws.send_bytes(pack_video(0, 3, b"pframe-despues"))
        self.assertTrue(await wait_until(lambda: self.backend.snapshot()["stats"]["video_frames"] == 2))
        self.assertEqual([f[0] for f in self.video.feeds], [True, False])
        self.assertEqual([f[1] for f in self.video.feeds], [b"keyframe", b"pframe-despues"])

        # Dictado iniciado desde el PC
        async with self.session.post(f"{self.base_url}/control", json={"action": "dictate_toggle"}) as resp:
            body = await resp.json()
        self.assertTrue(body["ok"])
        self.assertEqual(body["state"]["modes"]["dictation_phase"], "starting")
        cmd = await asyncio.wait_for(ws.receive_json(), 2)
        self.assertEqual(cmd, {"type": "cmd", "dictation": True})
        await ws.send_json({"type": "dictation_state", "state": "listening"})
        await ws.send_json({"type": "dictation_update", "text": "Hola "})
        await asyncio.sleep(0.12)
        await ws.send_json({"type": "dictation_update", "text": "Hola mundo"})
        await ws.send_json({"type": "dictation_done", "text": "Hola mundo."})
        self.assertTrue(await wait_until(lambda: self.injector.finish_calls == ["Hola mundo."]))
        # El primer parcial se agrupó a los 85 ms; el segundo se vació al finalizar.
        self.assertEqual(self.injector.feed_calls, ["Hola ", "Hola mundo"])
        self.assertTrue(await wait_until(lambda: self.backend.snapshot()["modes"]["dictation_phase"] == "idle"))

        # Dictado iniciado desde el teléfono (sin comando previo)
        await ws.send_json({"type": "dictation_state", "state": "listening"})
        await ws.send_json({"type": "dictation_update", "text": "Desde el teléfono"})
        await asyncio.sleep(0.12)
        await ws.send_json({"type": "dictation_cancel"})
        self.assertTrue(await wait_until(lambda: self.injector.cancel_calls == 1))
        self.assertIn("Desde el teléfono", self.injector.feed_calls)

        # Apagar cámara desde el PC
        async with self.session.post(f"{self.base_url}/control", json={"action": "camera_off"}) as resp:
            body = await resp.json()
        self.assertTrue(body["ok"])
        cmd = await asyncio.wait_for(ws.receive_json(), 2)
        self.assertEqual(cmd, {"type": "cmd", "camera": False})
        self.assertTrue(await wait_until(lambda: not self.video.running))

        # Micrófono desde el PC
        async with self.session.post(f"{self.base_url}/control", json={"action": "mic_off"}) as resp:
            body = await resp.json()
        cmd = await asyncio.wait_for(ws.receive_json(), 2)
        self.assertEqual(cmd, {"type": "cmd", "mic": False})
        self.assertFalse(body["state"]["modes"]["mic"])

        await ws.close()
        self.assertTrue(await wait_until(lambda: not self.backend.snapshot()["connection"]["connected"]))
        snap = self.backend.snapshot()
        self.assertFalse(snap["modes"]["mic"])
        self.assertFalse(snap["modes"]["camera"])

    async def test_commands_without_phone_fail_cleanly(self):
        async with self.session.post(f"{self.base_url}/control", json={"action": "mic_on"}) as resp:
            self.assertEqual(resp.status, 409)
            body = await resp.json()
        self.assertIn("teléfono", body["error"].lower())
        async with self.session.post(f"{self.base_url}/control", json={"action": "dictate_toggle"}) as resp:
            self.assertEqual(resp.status, 409)

    async def test_rotate_pair_code(self):
        ws = await self._connect()
        old = self.cfg.pair_code
        async with self.session.post(f"{self.base_url}/control", json={"action": "rotate_pair_code"}) as resp:
            body = await resp.json()
        self.assertTrue(body["ok"])
        self.assertNotEqual(body["state"]["pairing_code"], old)
        self.assertEqual(self.cfg.pair_code, body["state"]["pairing_code"])
        await ws.close()

    async def test_refresh_sends_capabilities_to_phone(self):
        ws = await self._connect()
        async with self.session.post(f"{self.base_url}/control", json={"action": "refresh"}) as resp:
            body = await resp.json()
        self.assertTrue(body["ok"])
        msg = await asyncio.wait_for(ws.receive_json(), 2)
        self.assertEqual(msg["type"], "capabilities")
        self.assertTrue(msg["camera_virtual"])
        self.assertTrue(msg["audio_virtual"])
        await ws.close()

    async def test_auth_replaces_previous_client(self):
        ws1 = await self._connect()
        ws2 = await self._connect()
        msg = await asyncio.wait_for(ws1.receive(), 2)
        self.assertIn(msg.type, (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSED, aiohttp.WSMsgType.CLOSING))
        snap = self.backend.snapshot()
        self.assertTrue(snap["connection"]["connected"])
        await ws2.close()


if __name__ == "__main__":
    unittest.main()
