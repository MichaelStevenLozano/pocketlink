"""Núcleo de PocketLink en el PC: WebSocket, audio, vídeo, dictado y descubrimiento."""

from __future__ import annotations

import asyncio
import contextlib
import copy
import logging
import re
import secrets
import threading
import time
from typing import Any

from aiohttp import WSMsgType, web

from . import __version__, shortcut
from .audio import AudioSink
from .config import Config, PROTOCOL_VERSION, runtime_dir
from .discovery import AdbBridge, DiscoveryBeacon
from .inject import DictationInjector
from .protocol import (
    FLAG_KEYFRAME,
    ProtocolError,
    decode_json,
    encode_json,
    unpack_audio,
    unpack_video,
)
from .video import VideoError, VideoService

log = logging.getLogger("pocketlink.backend")

WS_CLOSE_REPLACED = 4001
WS_CLOSE_UNAUTH = 4003


class BackendError(RuntimeError):
    """Error de comando que la interfaz puede mostrar al usuario."""


def _default_state(config: Config) -> dict[str, Any]:
    return {
        "version": __version__,
        "pc": {
            "name": config.pc_name,
            "id": config.pc_id,
            "port": config.port,
            "discovery_port": config.discovery_port,
            "control_port": config.control_port,
        },
        "pairing_code": config.pair_code,
        "pairing_code_pretty": config.pairing_code_pretty(),
        "connection": {
            "connected": False,
            "device": None,
            "android": None,
            "transport": None,
            "ip": None,
            "since": None,
        },
        "modes": {
            "mic": False,
            "camera": False,
            "dictation": False,
            "dictation_phase": "idle",
            "dictation_text": "",
            "camera_lens": "back",
            "camera_quality": "hd",
        },
        "stats": {
            "audio_packets": 0,
            "audio_bytes": 0,
            "audio_seconds": 0.0,
            "audio_level": 0.0,
            "video_frames": 0,
            "video_bytes": 0,
            "video_dropped": 0,
            "video_keyframes": 0,
            "video_fps": 0.0,
            "video_width": 0,
            "video_height": 0,
            "video_rotation": 0,
        },
        "last_error": None,
        "paired_at": None,
    }


class _Client:
    def __init__(self, ws: web.WebSocketResponse, ip: str) -> None:
        self.ws = ws
        self.ip = ip
        self.authed = False
        self.hello: dict[str, Any] = {}
        self.device = "Teléfono"
        self.android = ""
        self.transport = ""
        self.pair_attempts = 0
        self.connected_at = 0.0
        self.auth_timer: asyncio.TimerHandle | None = None


class PocketLinkBackend:
    """Backend completo, apto para usarse desde la GUI, la CLI o pruebas."""

    def __init__(
        self,
        config: Config,
        notifier=None,
        *,
        enable_adb: bool = True,
        enable_control: bool = True,
        enable_shortcut: bool | None = None,
        audio_sink: AudioSink | None = None,
        video_service: VideoService | None = None,
        injector: DictationInjector | None = None,
    ) -> None:
        self.config = config
        self.notifier = notifier
        self.enable_control = enable_control
        self.enable_shortcut = (
            enable_shortcut
            if enable_shortcut is not None
            else config.shortcut_enabled and not _env_flag("POCKETLINK_NO_SHORTCUT")
        )
        self.enable_discovery = not _env_flag("POCKETLINK_NO_DISCOVERY")
        self.audio = audio_sink or AudioSink(config.audio_rate)
        self.video = video_service or VideoService(preferred_device=config.video_device)
        self.video.set_error_callback(self._on_video_error)
        self.injector = injector or DictationInjector(
            on_state=self._on_inject_state, paste_shortcut=config.paste_shortcut
        )
        self.beacon = DiscoveryBeacon(config.discovery_port, self._beacon_payload)
        self.adb = AdbBridge(config, enabled=enable_adb)

        self._state = _default_state(config)
        self._lock = threading.RLock()
        self.loop: asyncio.AbstractEventLoop | None = None
        self._thread: threading.Thread | None = None
        self._ready = threading.Event()
        self._start_error: BaseException | None = None
        self._stop_event: asyncio.Event | None = None
        self._client: _Client | None = None
        self._ws_runner: web.AppRunner | None = None
        self._control_runner: web.AppRunner | None = None
        self._stats_task: asyncio.Task | None = None
        self._inject_info = {"active": False, "error": None, "ready": False, "backend": "uinput"}
        self._audio_active = False
        self._pending_inject_text: str | None = None
        self._inject_flush_handle: asyncio.TimerHandle | None = None
        self._last_audio_time = 0.0
        self._last_video_time = 0.0
        self._last_stats_notify = 0.0
        self._last_frames_count = 0
        self._last_frames_time = 0.0
        self._video_running_expected = False
        self._cleaning_video_error = False

    # ------------------------------------------------------------------ helpers
    @staticmethod
    def _env_flag(name: str) -> bool:
        return _env_flag(name)

    def _beacon_payload(self) -> dict[str, Any]:
        return {
            "pocketlink": PROTOCOL_VERSION,
            "type": "beacon",
            "protocol": PROTOCOL_VERSION,
            "pc_id": self.config.pc_id,
            "name": self.config.pc_name,
            "port": self.config.port,
            "version": __version__,
        }

    def _notify(self, *, force: bool = True) -> None:
        if not self.notifier:
            return
        if not force and self.loop:
            now = self.loop.time()
            if now - self._last_stats_notify < 0.2:
                return
            self._last_stats_notify = now
        try:
            self.notifier()
        except Exception:  # noqa: BLE001
            log.debug("El notificador falló", exc_info=True)

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            state = copy.deepcopy(self._state)
        audio_ready = bool(self.audio.ready)
        video_ready = bool(self.video.available)
        inject_ready = bool(self._inject_info.get("ready"))
        state["sinks"] = {
            "audio": {
                "ready": audio_ready,
                "source": "PocketLink_Mic",
                "error": None if audio_ready else self.audio.error,
            },
            "video": {
                "ready": video_ready,
                "device": self.video.device if video_ready and not self.video.test_sink else None,
                "description": self.video.description(),
                "error": self.video.last_error if not video_ready else None,
                "pipeline_error": self.video.last_error if video_ready and not self.video.running else None,
            },
            "input": {
                "ready": inject_ready or (self.injector.ready and not self._inject_info.get("error")),
                "backend": self._inject_info.get("backend") or self.injector.backend_description(),
                "error": self._inject_info.get("error") or self.injector.error,
            },
            "shortcut": copy.deepcopy(getattr(self, "_shortcut_status", {
                "supported": False,
                "installed": False,
                "binding": self.config.shortcut_binding,
                "binding_label": shortcut.format_binding(self.config.shortcut_binding),
                "command": self.config.shortcut_command,
                "error": None,
            })),
        }
        caps = state.setdefault("capabilities", {})
        caps["audio_virtual"] = audio_ready
        caps["camera_virtual"] = video_ready
        caps["dictation_input"] = bool(state["sinks"]["input"]["ready"])
        caps["dictation"] = True
        return state

    # ------------------------------------------------------------------ lifecycle
    def start_thread(self) -> None:
        """Arranca el backend en un hilo con su propio bucle asyncio."""
        if self._thread and self._thread.is_alive():
            return
        self._ready.clear()
        self._start_error = None
        self._thread = threading.Thread(target=self._thread_main, name="pocketlink-backend", daemon=True)
        self._thread.start()
        if not self._ready.wait(timeout=12):
            raise BackendError("El backend tardó demasiado en iniciar")
        if self._start_error:
            raise BackendError(str(self._start_error))

    def _thread_main(self) -> None:
        try:
            asyncio.run(self._thread_async())
        except BaseException as exc:  # noqa: BLE001
            self._start_error = exc
            self._ready.set()
            log.exception("El backend se detuvo con error")

    async def _thread_async(self) -> None:
        try:
            await self.start()
        except BaseException as exc:  # noqa: BLE001
            self._start_error = exc
            self._ready.set()
            with contextlib.suppress(Exception):
                await self._cleanup_partial()
            return
        self._ready.set()
        assert self._stop_event is not None
        await self._stop_event.wait()
        await self.stop()

    def stop_thread(self, timeout: float = 8.0) -> None:
        if self.loop and self._stop_event and self._thread and self._thread.is_alive():
            self.loop.call_soon_threadsafe(self._stop_event.set)
            self._thread.join(timeout=timeout)
        self._thread = None

    def call(self, coro, timeout: float = 15.0):
        """Ejecuta una corrutina del backend desde otro hilo y devuelve su resultado."""
        if not self.loop:
            raise BackendError("El backend no está iniciado")
        future = asyncio.run_coroutine_threadsafe(coro, self.loop)
        return future.result(timeout=timeout)

    async def start(self) -> None:
        self.loop = asyncio.get_running_loop()
        self._stop_event = asyncio.Event()
        runtime_dir().mkdir(parents=True, exist_ok=True)

        audio_ok = await asyncio.to_thread(self.audio.start)
        log.info("Audio virtual: %s", "listo" if audio_ok else self.audio.error)
        self.video.detect(fallback=True)
        log.info("Cámara virtual: %s", self.video.description())

        self._shortcut_status = await asyncio.to_thread(self._init_shortcut)
        self.injector.start()

        ws_app = web.Application()
        ws_app.router.add_get("/ws", self._ws_handler)
        self._ws_runner = web.AppRunner(ws_app, access_log=None)
        await self._ws_runner.setup()
        ws_site = web.TCPSite(self._ws_runner, "0.0.0.0", self.config.port, reuse_address=True)
        try:
            await ws_site.start()
        except OSError as exc:
            raise BackendError(f"No se pudo abrir el puerto {self.config.port}: {exc}") from exc

        if self.enable_control:
            control_app = web.Application()
            control_app.router.add_get("/status", self._http_status)
            control_app.router.add_post("/control", self._http_control)
            control_app.router.add_get("/health", self._http_health)
            self._control_runner = web.AppRunner(control_app, access_log=None)
            await self._control_runner.setup()
            ctrl_site = web.TCPSite(self._control_runner, "127.0.0.1", self.config.control_port, reuse_address=True)
            try:
                await ctrl_site.start()
            except OSError as exc:
                raise BackendError(
                    f"No se pudo abrir el puerto de control {self.config.control_port}: {exc}"
                ) from exc

        self._stats_task = asyncio.create_task(self._stats_loop(), name="pocketlink-stats")
        if self.enable_discovery:
            await self.beacon.start(lambda: self._client is None)
        await self.adb.start()
        log.info("Backend listo en ws://0.0.0.0:%s (control 127.0.0.1:%s)", self.config.port, self.config.control_port)
        self._notify()

    async def _cleanup_partial(self) -> None:
        for attr in ("_stats_task",):
            task = getattr(self, attr, None)
            if task:
                task.cancel()
        if self._ws_runner:
            with contextlib.suppress(Exception):
                await self._ws_runner.cleanup()
            self._ws_runner = None
        if self._control_runner:
            with contextlib.suppress(Exception):
                await self._control_runner.cleanup()
            self._control_runner = None

    def _init_shortcut(self) -> dict[str, Any]:
        status = shortcut.get_status(self.config.shortcut_binding, self.config.shortcut_command)
        if self.enable_shortcut and status.get("supported") and not status.get("installed"):
            result = shortcut.install(self.config.shortcut_binding, self.config.shortcut_command)
            if result.get("ok"):
                status = shortcut.get_status(self.config.shortcut_binding, self.config.shortcut_command)
            else:
                status["error"] = result.get("error")
                log.warning("No se pudo instalar el atajo: %s", result.get("error"))
        return status

    async def stop(self) -> None:
        log.info("Deteniendo backend…")
        client, self._client = self._client, None
        if client and not client.ws.closed:
            with contextlib.suppress(Exception):
                await client.ws.close(code=1001, message=b"server shutdown")
        if self._stats_task:
            self._stats_task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._stats_task
            self._stats_task = None
        if self.enable_discovery:
            with contextlib.suppress(Exception):
                await self.beacon.stop()
        with contextlib.suppress(Exception):
            await self.adb.stop()
        self._cancel_inject_pending()
        with contextlib.suppress(Exception):
            await self.video.stop()
        with contextlib.suppress(Exception):
            await asyncio.to_thread(self.injector.stop)
        if self._ws_runner:
            with contextlib.suppress(Exception):
                await self._ws_runner.cleanup()
            self._ws_runner = None
        if self._control_runner:
            with contextlib.suppress(Exception):
                await self._control_runner.cleanup()
            self._control_runner = None
        with contextlib.suppress(Exception):
            await asyncio.to_thread(self.audio.close)
        log.info("Backend detenido")

    # ------------------------------------------------------------------ callbacks de componentes
    def _on_inject_state(self, info: dict[str, Any]) -> None:
        loop = self.loop
        if loop and not loop.is_closed():
            loop.call_soon_threadsafe(self._apply_inject_state, info)

    def _apply_inject_state(self, info: dict[str, Any]) -> None:
        self._inject_info = dict(info)
        if info.get("error"):
            with self._lock:
                self._state["last_error"] = str(info["error"])
        self._notify()

    def _on_video_error(self, message: str) -> None:
        # Se ejecuta en el bucle del backend.
        self._video_running_expected = False
        with self._lock:
            self._state["last_error"] = message
            self._state["modes"]["camera"] = False
        self._send_json_bg({"type": "error", "scope": "camera", "message": message})
        self._notify()
        # Aseguramos cerrar cualquier proceso ffmpeg que haya quedado vivo.
        if not self._cleaning_video_error and self.loop:
            self._cleaning_video_error = True
            self.loop.create_task(self._cleanup_video_error())

    async def _cleanup_video_error(self) -> None:
        try:
            await self.video.stop()
        except Exception:  # noqa: BLE001
            log.debug("No se pudo limpiar el pipeline de vídeo tras el error", exc_info=True)
        finally:
            self._cleaning_video_error = False

    def _send_json_bg(self, payload: dict[str, Any]) -> None:
        client = self._client
        if client and not client.ws.closed:
            asyncio.create_task(self._safe_send(client, payload))

    async def _safe_send(self, client: _Client, payload: dict[str, Any]) -> None:
        if client.ws.closed:
            return
        with contextlib.suppress(Exception):
            await client.ws.send_str(encode_json(payload))

    # ------------------------------------------------------------------ WebSocket
    async def _ws_handler(self, request: web.Request) -> web.StreamResponse:
        ws = web.WebSocketResponse(heartbeat=25.0, max_msg_size=8 * 1024 * 1024, compress=False)
        await ws.prepare(request)
        client = _Client(ws, request.remote or "")
        # Margen amplio para que el usuario tenga tiempo de escribir el código de 6 dígitos.
        client.auth_timer = self.loop.call_later(90.0, self._auth_timeout, client) if self.loop else None
        log.info("Conexión WebSocket desde %s", client.ip)
        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    await self._handle_text(client, msg.data)
                elif msg.type == WSMsgType.BINARY:
                    if client.authed:
                        await self._handle_binary(client, msg.data)
                elif msg.type == WSMsgType.ERROR:
                    log.debug("Error WebSocket: %s", ws.exception())
                    break
        finally:
            if client.auth_timer:
                client.auth_timer.cancel()
            if self._client is client:
                self._client = None
                with contextlib.suppress(Exception):
                    await self.video.stop()
                self._cancel_inject_pending()
                if self._dictation_active():
                    with contextlib.suppress(Exception):
                        await asyncio.to_thread(self.injector.finish)
                with self._lock:
                    self._state["connection"].update(
                        {"connected": False, "device": None, "android": None, "transport": None, "ip": None, "since": None}
                    )
                    self._state["modes"].update(
                        {"mic": False, "camera": False, "dictation": False, "dictation_phase": "idle", "dictation_text": ""}
                    )
                    self._state["stats"]["audio_level"] = 0.0
                    self._state["stats"]["video_fps"] = 0.0
                self._audio_active = False
                self._video_running_expected = False
                self.beacon.trigger()
                log.info("Teléfono desconectado (%s)", client.ip)
                self._notify()
        return ws

    def _auth_timeout(self, client: _Client) -> None:
        if not client.authed and not client.ws.closed:
            asyncio.create_task(client.ws.close(code=WS_CLOSE_UNAUTH, message=b"auth timeout"))

    async def _handle_text(self, client: _Client, raw: str) -> None:
        msg = decode_json(raw)
        if not msg:
            return
        mtype = msg.get("type")
        if not client.authed:
            await self._handle_unauthed(client, msg)
            return
        if self._client is not client:
            return
        try:
            await self._handle_authed(client, mtype, msg)
        except BackendError as exc:
            await self._safe_send(client, {"type": "error", "message": str(exc)})
        except Exception:  # noqa: BLE001
            log.exception("Error procesando mensaje %s", mtype)

    async def _handle_unauthed(self, client: _Client, msg: dict[str, Any]) -> None:
        mtype = msg.get("type")
        if mtype == "hello":
            client.hello = msg
            client.device = str(msg.get("device") or "Teléfono")[:60]
            client.android = str(msg.get("android") or "")[:20]
            token = str(msg.get("token") or "")
            if token and secrets.compare_digest(token, self.config.auth_token):
                await self._authenticate(client)
            else:
                await self._safe_send(
                    client,
                    {
                        "type": "pair_required",
                        "name": self.config.pc_name,
                        "pc_id": self.config.pc_id,
                        "port": self.config.port,
                        "protocol": PROTOCOL_VERSION,
                    },
                )
        elif mtype == "pair":
            if not client.hello:
                await self._safe_send(client, {"type": "pair_failed", "message": "Falta el saludo inicial"})
                return
            if client.pair_attempts >= 5:
                await self._safe_send(client, {"type": "pair_failed", "message": "Demasiados intentos"})
                await client.ws.close(code=WS_CLOSE_UNAUTH, message=b"too many attempts")
                return
            client.pair_attempts += 1
            code = re.sub(r"\D", "", str(msg.get("code") or ""))
            if len(code) == 6 and secrets.compare_digest(code, self.config.pair_code):
                await self._safe_send(
                    client,
                    {
                        "type": "paired",
                        "token": self.config.auth_token,
                        "pc_id": self.config.pc_id,
                        "name": self.config.pc_name,
                        "port": self.config.port,
                    },
                )
                with self._lock:
                    self._state["paired_at"] = time.time()
                log.info("Nuevo teléfono vinculado: %s", client.device)
                await self._authenticate(client)
            else:
                await self._safe_send(client, {"type": "pair_failed", "message": "Código incorrecto"})
        else:
            await self._safe_send(client, {"type": "pair_required", "name": self.config.pc_name, "pc_id": self.config.pc_id})

    async def _authenticate(self, client: _Client) -> None:
        if client.auth_timer:
            client.auth_timer.cancel()
            client.auth_timer = None
        previous = self._client
        if previous and previous is not client and not previous.ws.closed:
            with contextlib.suppress(Exception):
                await previous.ws.close(code=WS_CLOSE_REPLACED, message=b"replaced")
        self._client = client
        client.authed = True
        client.connected_at = time.time()
        client.transport = "usb" if client.ip in ("127.0.0.1", "::1", "::ffff:127.0.0.1") else "wifi"
        # Estado limpio para la nueva conexión.
        with contextlib.suppress(Exception):
            await self.video.stop()
        self._cancel_inject_pending()
        if self._dictation_active():
            with contextlib.suppress(Exception):
                await asyncio.to_thread(self.injector.finish)
        self._audio_active = False
        self._video_running_expected = False
        self._last_audio_time = self._last_video_time = self.loop.time()
        with self._lock:
            self._state["connection"] = {
                "connected": True,
                "device": client.device,
                "android": client.android,
                "transport": client.transport,
                "ip": client.ip,
                "since": client.connected_at,
            }
            self._state["modes"].update(
                {
                    "mic": False,
                    "camera": False,
                    "dictation": False,
                    "dictation_phase": "idle",
                    "dictation_text": "",
                    "camera_lens": "back",
                    "camera_quality": "hd",
                }
            )
            st = self._state["stats"]
            st.update(
                {
                    "audio_packets": 0,
                    "audio_bytes": 0,
                    "audio_seconds": 0.0,
                    "audio_level": 0.0,
                    "video_frames": 0,
                    "video_bytes": 0,
                    "video_dropped": 0,
                    "video_keyframes": 0,
                    "video_fps": 0.0,
                    "video_width": 0,
                    "video_height": 0,
                    "video_rotation": 0,
                }
            )
            self._state["last_error"] = None
        self._last_frames_count = 0
        self._last_frames_time = self.loop.time()
        log.info("Teléfono autenticado: %s (%s) vía %s", client.device, client.android, client.transport)
        await self._safe_send(
            client,
            {
                "type": "auth_ok",
                "pc_name": self.config.pc_name,
                "pc_id": self.config.pc_id,
                "port": self.config.port,
                "protocol": PROTOCOL_VERSION,
                "audio_rate": self.config.audio_rate,
                "capabilities": {
                    "audio_virtual": bool(self.audio.ready),
                    "camera_virtual": bool(self.video.available),
                    "dictation_input": bool(self.snapshot()["capabilities"]["dictation_input"]),
                },
            },
        )
        self._notify()

    async def _handle_authed(self, client: _Client, mtype: str | None, msg: dict[str, Any]) -> None:
        if mtype == "status":
            with self._lock:
                modes = self._state["modes"]
                if "mic" in msg:
                    modes["mic"] = bool(msg["mic"])
                if "camera" in msg:
                    modes["camera"] = bool(msg["camera"])
                if "camera_lens" in msg and msg["camera_lens"] in ("back", "front"):
                    modes["camera_lens"] = msg["camera_lens"]
                if "camera_quality" in msg and msg["camera_quality"] in ("hd", "sd"):
                    modes["camera_quality"] = msg["camera_quality"]
            self._notify()
        elif mtype == "audio_start":
            self._audio_active = True
            with self._lock:
                self._state["modes"]["mic"] = True
            self._last_audio_time = self.loop.time()
            if not self.audio.ready:
                await self._safe_send(
                    client, {"type": "error", "scope": "mic", "message": self.audio.error or "Micrófono virtual no disponible"}
                )
            self._notify()
        elif mtype == "audio_stop":
            self._audio_active = False
            with self._lock:
                self._state["modes"]["mic"] = False
                self._state["stats"]["audio_level"] = 0.0
            self._notify()
        elif mtype == "video_start":
            if not self._video_running_expected:
                self._video_running_expected = True
            if not self.video.test_sink:
                self.video.detect(fallback=True)
            rotation = int(msg.get("rotation") or 0) % 360
            try:
                await self.video.start(rotation)
            except VideoError as exc:
                self._video_running_expected = False
                with self._lock:
                    self._state["modes"]["camera"] = False
                    self._state["last_error"] = str(exc)
                await self._safe_send(client, {"type": "error", "scope": "camera", "message": str(exc)})
                self._notify()
                return
            with self._lock:
                self._state["modes"]["camera"] = True
                st = self._state["stats"]
                st["video_rotation"] = rotation
                st["video_width"] = int(msg.get("width") or 0)
                st["video_height"] = int(msg.get("height") or 0)
                st["video_frames"] = 0
                st["video_bytes"] = 0
                st["video_dropped"] = 0
                st["video_keyframes"] = 0
                st["video_fps"] = 0.0
            self._last_video_time = self.loop.time()
            self._last_frames_count = 0
            self._last_frames_time = self.loop.time()
            log.info(
                "Vídeo iniciado: %sx%s rot=%s (%s)",
                msg.get("width"),
                msg.get("height"),
                rotation,
                msg.get("quality") or "hd",
            )
            self._notify()
        elif mtype == "video_stop":
            await self.video.stop()
            self._video_running_expected = False
            with self._lock:
                self._state["modes"]["camera"] = False
                self._state["stats"]["video_fps"] = 0.0
            self._notify()
        elif mtype == "dictation_state":
            await self._handle_dictation_state(msg)
        elif mtype == "dictation_update":
            await self._handle_dictation_update(msg)
        elif mtype == "dictation_done":
            text = msg.get("text")
            await self._finish_dictation(text=str(text) if text is not None else None, cancel=False)
        elif mtype == "dictation_cancel":
            await self._finish_dictation(text=None, cancel=True)
        elif mtype == "notice":
            message = str(msg.get("message") or "").strip()
            if message:
                with self._lock:
                    if msg.get("level") == "error":
                        self._state["last_error"] = message
                if msg.get("level") == "error":
                    log.warning("Aviso del teléfono: %s", message)
                self._notify()
        elif mtype == "pong":
            pass

    # ------------------------------------------------------------------ dictado
    def _dictation_active(self) -> bool:
        return self._state["modes"]["dictation_phase"] in ("starting", "listening", "stopping")

    # Los resultados parciales del reconocedor de voz llegan varias veces por segundo y se
    # revisan entre sí. Agrupamos las actualizaciones ~85 ms y enviamos solo la más reciente,
    # evitando una cola de retrocesos/pegados cuando el teléfono revisa una frase.
    def _schedule_inject_flush(self) -> None:
        if self._inject_flush_handle is None and self.loop:
            self._inject_flush_handle = self.loop.call_later(0.085, self._flush_inject_pending)

    def _flush_inject_pending(self) -> None:
        if self._inject_flush_handle is not None:
            self._inject_flush_handle.cancel()
            self._inject_flush_handle = None
        text = self._pending_inject_text
        self._pending_inject_text = None
        if text is not None:
            self.injector.feed(text)

    def _cancel_inject_pending(self) -> None:
        if self._inject_flush_handle is not None:
            self._inject_flush_handle.cancel()
            self._inject_flush_handle = None
        self._pending_inject_text = None

    async def _handle_dictation_state(self, msg: dict[str, Any]) -> None:
        state = str(msg.get("state") or "")
        text = msg.get("text")
        if state == "listening":
            with self._lock:
                if self._state["modes"]["dictation_phase"] == "idle":
                    self._state["modes"]["dictation_text"] = ""
                self._state["modes"]["dictation"] = True
                self._state["modes"]["dictation_phase"] = "listening"
            if text is not None:
                await self._handle_dictation_update({"text": text})
            self._notify()
        elif state in ("idle", "done", "stopped"):
            await self._finish_dictation(text=str(text) if text is not None else None, cancel=False)
        elif state == "error":
            message = str(msg.get("message") or "El dictado no pudo iniciarse en el teléfono")
            with self._lock:
                self._state["last_error"] = message
            await self._finish_dictation(text=None, cancel=False)

    async def _handle_dictation_update(self, msg: dict[str, Any]) -> None:
        text = str(msg.get("text") or "")
        with self._lock:
            modes = self._state["modes"]
            if modes["dictation_phase"] == "idle":
                modes["dictation_phase"] = "listening"
                modes["dictation"] = True
            modes["dictation_text"] = text
        self._pending_inject_text = text
        self._schedule_inject_flush()
        self._notify()

    async def _finish_dictation(self, *, text: str | None, cancel: bool) -> None:
        if cancel:
            self._cancel_inject_pending()
            await asyncio.to_thread(self.injector.cancel)
        else:
            self._flush_inject_pending()
            await asyncio.to_thread(self.injector.finish, text)
        with self._lock:
            modes = self._state["modes"]
            modes["dictation"] = False
            modes["dictation_phase"] = "idle"
            if cancel:
                modes["dictation_text"] = ""
        self._notify()

    async def toggle_dictation(self) -> dict[str, Any]:
        return await self.set_dictation(not self._dictation_active())

    async def set_dictation(self, enabled: bool) -> dict[str, Any]:
        client = self._require_client()
        with self._lock:
            phase = self._state["modes"]["dictation_phase"]
            active = phase in ("starting", "listening", "stopping")
        if enabled and not active:
            with self._lock:
                self._state["modes"]["dictation"] = True
                self._state["modes"]["dictation_phase"] = "starting"
                self._state["modes"]["dictation_text"] = ""
                self._state["last_error"] = None
            await self._safe_send(client, {"type": "cmd", "dictation": True})
            self._notify()
        elif not enabled and active:
            # El teléfono confirmará con dictation_done / dictation_state idle.
            with self._lock:
                self._state["modes"]["dictation"] = False
                if phase in ("starting", "listening"):
                    self._state["modes"]["dictation_phase"] = "stopping"
            await self._safe_send(client, {"type": "cmd", "dictation": False})
            self._notify()
        return self.snapshot()

    # ------------------------------------------------------------------ binario
    async def _handle_binary(self, client: _Client, data: bytes) -> None:
        if self._client is not client or not data:
            return
        kind = data[0]
        if kind == 1:
            if not self.audio.ready:
                return
            try:
                _seq, pcm = unpack_audio(data)
            except ProtocolError:
                return
            self.audio.write_pcm(pcm)
            now = self.loop.time()
            self._last_audio_time = now
            self._audio_active = True
            level = AudioSink.level_from_pcm(pcm)
            with self._lock:
                modes = self._state["modes"]
                if not modes["mic"]:
                    modes["mic"] = True
                st = self._state["stats"]
                st["audio_packets"] += 1
                st["audio_bytes"] += len(pcm)
                st["audio_seconds"] += (len(pcm) / 2) / self.config.audio_rate
                prev = st["audio_level"]
                st["audio_level"] = round(prev * 0.55 + level * 0.45, 4) if level > 0 else round(prev * 0.75, 4)
            self._notify(force=False)
        elif kind == 2:
            if not self.video.running:
                return
            try:
                flags, _pts, payload = unpack_video(data)
            except ProtocolError:
                return
            keyframe = bool(flags & FLAG_KEYFRAME)
            now = self.loop.time()
            self._last_video_time = now
            # Tras (re)iniciar ffmpeg esperamos un keyframe: los P-frames sueltos no ayudan.
            if not self.video.accepting:
                if not keyframe:
                    return
                self.video.accepting = True
            accepted = self.video.feed(payload, keyframe)
            with self._lock:
                modes = self._state["modes"]
                modes["camera"] = True
                st = self._state["stats"]
                st["video_frames"] += 1
                st["video_bytes"] += len(payload)
                if keyframe:
                    st["video_keyframes"] += 1
                if not accepted:
                    st["video_dropped"] += 1
            self._notify(force=False)

    async def _stats_loop(self) -> None:
        try:
            while True:
                active = bool(self._client) and (
                    self._state["modes"]["mic"] or self._state["modes"]["camera"] or self._dictation_active()
                )
                await asyncio.sleep(1.0 if active else 8.0)
                if not self._client:
                    continue
                now = self.loop.time() if self.loop else time.monotonic()
                with self._lock:
                    st = self._state["stats"]
                    frames = st["video_frames"]
                    dt = max(0.001, now - self._last_frames_time)
                    if self._last_frames_time and frames != self._last_frames_count:
                        inst = (frames - self._last_frames_count) / dt
                        st["video_fps"] = round(st["video_fps"] * 0.5 + inst * 0.5, 1)
                        self._last_frames_count = frames
                        self._last_frames_time = now
                    elif self._last_video_time and now - self._last_video_time > 2.0:
                        st["video_fps"] = 0.0
                        self._last_frames_count = frames
                        self._last_frames_time = now
                    if self._last_audio_time and now - self._last_audio_time > 0.6:
                        st["audio_level"] = round(st["audio_level"] * 0.5, 4)
                    if self._state["modes"]["camera"] and not self.video.running and self._video_running_expected:
                        self._state["modes"]["camera"] = False
                        self._state["stats"]["video_fps"] = 0.0
                if active:
                    self._notify(force=True)
        except asyncio.CancelledError:
            raise
        except Exception:  # noqa: BLE001
            log.exception("Bucle de estadísticas falló")

    # ------------------------------------------------------------------ comandos del PC
    def _require_client(self) -> _Client:
        client = self._client
        if not client or not client.authed or client.ws.closed:
            raise BackendError("No hay ningún teléfono conectado")
        return client

    async def set_mic(self, enabled: bool) -> dict[str, Any]:
        client = self._require_client()
        if enabled and not self.audio.ready:
            raise BackendError(
                "El micrófono virtual no está disponible. "
                + (self.audio.error or "Comprueba que PipeWire/PulseAudio esté iniciado.")
            )
        with self._lock:
            self._state["modes"]["mic"] = bool(enabled)
            self._state["last_error"] = None
        await self._safe_send(client, {"type": "cmd", "mic": bool(enabled)})
        self._notify()
        return self.snapshot()

    async def set_camera(self, enabled: bool) -> dict[str, Any]:
        client = self._require_client()
        if enabled:
            if not self.video.test_sink:
                self.video.detect(fallback=True)
            if not self.video.available:
                raise BackendError(
                    "La cámara virtual no está disponible. Instala y carga v4l2loopback "
                    "(ejecuta scripts/setup-system.sh) y pulsa «Reintentar»."
                )
            with self._lock:
                self._state["modes"]["camera"] = True
                self._state["last_error"] = None
            await self._safe_send(client, {"type": "cmd", "camera": True})
            self._notify()
        else:
            with self._lock:
                self._state["modes"]["camera"] = False
                self._state["stats"]["video_fps"] = 0.0
            self._video_running_expected = False
            await self._safe_send(client, {"type": "cmd", "camera": False})
            with contextlib.suppress(Exception):
                await self.video.stop()
            self._notify()
        return self.snapshot()

    async def rotate_pair_code(self) -> dict[str, Any]:
        code = self.config.rotate_pair_code()
        with self._lock:
            self._state["pairing_code"] = code
            self._state["pairing_code_pretty"] = self.config.pairing_code_pretty()
        self._notify()
        return self.snapshot()

    async def refresh_sinks(self) -> dict[str, Any]:
        if not self.audio.ready:
            await asyncio.to_thread(self.audio.start)
        self.video.detect(fallback=True)
        status = await asyncio.to_thread(
            shortcut.get_status, self.config.shortcut_binding, self.config.shortcut_command
        )
        if self.enable_shortcut and status.get("supported") and not status.get("installed"):
            res = await asyncio.to_thread(
                shortcut.install, self.config.shortcut_binding, self.config.shortcut_command
            )
            if res.get("ok"):
                status = await asyncio.to_thread(
                    shortcut.get_status, self.config.shortcut_binding, self.config.shortcut_command
                )
        self._shortcut_status = status
        # El teléfono debe enterarse de que la cámara virtual ya está disponible sin reconectar.
        await self._send_capabilities()
        self._notify()
        return self.snapshot()

    async def _send_capabilities(self) -> None:
        client = self._client
        if not client or not client.authed or client.ws.closed:
            return
        await self._safe_send(
            client,
            {
                "type": "capabilities",
                "audio_virtual": bool(self.audio.ready),
                "camera_virtual": bool(self.video.available),
                "dictation_input": bool(self.snapshot()["capabilities"]["dictation_input"]),
            },
        )

    async def install_shortcut(self) -> dict[str, Any]:
        res = await asyncio.to_thread(shortcut.install, self.config.shortcut_binding, self.config.shortcut_command)
        if not res.get("ok"):
            raise BackendError(res.get("error") or "No se pudo instalar el atajo")
        self._shortcut_status = res.get("status") or shortcut.get_status(
            self.config.shortcut_binding, self.config.shortcut_command
        )
        self._notify()
        return self.snapshot()

    async def remove_shortcut(self) -> dict[str, Any]:
        await asyncio.to_thread(shortcut.uninstall)
        self._shortcut_status = shortcut.get_status(self.config.shortcut_binding, self.config.shortcut_command)
        self._notify()
        return self.snapshot()

    # ------------------------------------------------------------------ HTTP de control
    async def _http_status(self, request: web.Request) -> web.Response:
        return web.json_response(self.snapshot())

    async def _http_health(self, request: web.Request) -> web.Response:
        return web.json_response({"ok": True, "version": __version__})

    async def _http_control(self, request: web.Request) -> web.Response:
        try:
            body = await request.json()
        except Exception:  # noqa: BLE001
            return web.json_response({"ok": False, "error": "JSON inválido"}, status=400)
        if not isinstance(body, dict):
            return web.json_response({"ok": False, "error": "Se esperaba un objeto JSON"}, status=400)
        action = str(body.get("action") or "").strip()
        try:
            if action == "dictate_toggle":
                state = await self.toggle_dictation()
            elif action == "dictate_start":
                state = await self.set_dictation(True)
            elif action == "dictate_stop":
                state = await self.set_dictation(False)
            elif action == "mic_on":
                state = await self.set_mic(True)
            elif action == "mic_off":
                state = await self.set_mic(False)
            elif action == "camera_on":
                state = await self.set_camera(True)
            elif action == "camera_off":
                state = await self.set_camera(False)
            elif action == "set_mode":
                mode = str(body.get("mode") or "")
                value = bool(body.get("value"))
                if mode == "mic":
                    state = await self.set_mic(value)
                elif mode == "camera":
                    state = await self.set_camera(value)
                elif mode == "dictation":
                    state = await self.set_dictation(value)
                else:
                    raise BackendError(f"Modo desconocido: {mode}")
            elif action == "rotate_pair_code":
                state = await self.rotate_pair_code()
            elif action == "refresh":
                state = await self.refresh_sinks()
            elif action == "shortcut_install":
                state = await self.install_shortcut()
            elif action == "shortcut_remove":
                state = await self.remove_shortcut()
            elif action == "status":
                state = self.snapshot()
            else:
                raise BackendError(f"Acción desconocida: {action or '(vacía)'}")
            return web.json_response({"ok": True, "state": state})
        except BackendError as exc:
            return web.json_response({"ok": False, "error": str(exc), "state": self.snapshot()}, status=409)
        except Exception as exc:  # noqa: BLE001
            log.exception("Error en /control (%s)", action)
            return web.json_response({"ok": False, "error": str(exc), "state": self.snapshot()}, status=500)


def _env_flag(name: str) -> bool:
    import os

    return os.environ.get(name, "").strip().lower() in ("1", "true", "yes", "on")
