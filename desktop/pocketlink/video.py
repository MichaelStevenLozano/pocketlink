"""Cámara virtual: H.264 del teléfono -> ffmpeg -> v4l2loopback (o archivo de prueba)."""

from __future__ import annotations

import asyncio
import contextlib
import logging
import os
import shutil
import time
from pathlib import Path

log = logging.getLogger("pocketlink.video")

OUT_W, OUT_H = 1280, 720
FFMPEG = shutil.which("ffmpeg") or "ffmpeg"


class VideoError(RuntimeError):
    pass


def find_loopback_device(preferred: str | None = None) -> str | None:
    """Busca un dispositivo v4l2loopback; prefiere la etiqueta 'PocketLink Camera'."""
    if preferred and os.path.exists(preferred):
        return preferred
    candidates: list[tuple[int, str]] = []
    sys_dir = Path("/sys/class/video4linux")
    if sys_dir.is_dir():
        for entry in sys_dir.glob("video*"):
            try:
                name = (entry / "name").read_text(encoding="utf-8", errors="replace").strip()
            except OSError:
                continue
            if not name:
                continue
            dev = f"/dev/{entry.name}"
            if not os.path.exists(dev):
                continue
            low = name.lower()
            score = -1
            if "pocketlink" in low:
                score = 0
            elif "dummy video device" in low or "v4l2 loopback" in low or "v4l2loopback" in low:
                score = 1
            if score >= 0:
                candidates.append((score, dev))
    if not candidates:
        return None
    candidates.sort()
    return candidates[0][1]


def rotation_filter(rotation: int) -> str:
    """Filtro ffmpeg que endereza la imagen y la encaja en 1280x720 (siempre 16:9)."""
    rot = int(rotation) % 360
    prefix = {90: "transpose=1,", 180: "transpose=1,transpose=1,", 270: "transpose=2,"}.get(rot, "")
    return (
        prefix
        + f"scale={OUT_W}:{OUT_H}:force_original_aspect_ratio=decrease,"
        + f"pad={OUT_W}:{OUT_H}:(ow-iw)/2:(oh-ih)/2:color=black,setsar=1,format=yuv420p"
    )


class VideoService:
    """Gestiona el proceso ffmpeg que alimenta la cámara virtual.

    ``POCKETLINK_VIDEO_SINK`` permite usar un archivo (.jpg o .yuv) en pruebas y
    desarrollo cuando no hay v4l2loopback disponible.
    """

    def __init__(self, preferred_device: str | None = None, test_sink: str | None = None) -> None:
        self.preferred_device = preferred_device or None
        self.test_sink = test_sink if test_sink is not None else os.environ.get("POCKETLINK_VIDEO_SINK")
        self.device: str | None = None
        self.last_error: str | None = None
        self.proc: asyncio.subprocess.Process | None = None
        self._queue: asyncio.Queue[bytes | None] | None = None
        self._writer_task: asyncio.Task | None = None
        self._stderr_task: asyncio.Task | None = None
        self._monitor_task: asyncio.Task | None = None
        self._stderr_tail: list[str] = []
        self._stopping = False
        self._rotation = 0
        self._on_error = None
        self.running = False
        self.accepting = False
        self.started_at: float = 0.0
        self.detect(fallback=False)

    # -- detección ---------------------------------------------------------
    def detect(self, fallback: bool = True) -> bool:
        """Actualiza el sumidero disponible. Devuelve True si se puede emitir vídeo."""
        if self.test_sink:
            self.device = f"test:{self.test_sink}"
            return True
        self.device = find_loopback_device(self.preferred_device)
        if self.device:
            return True
        if fallback:
            self.last_error = (
                "v4l2loopback no está disponible. Instala el módulo y vuelve a intentarlo."
            )
        return False

    def description(self) -> str:
        if self.test_sink:
            return f"prueba ({self.test_sink})"
        return self.device or "sin dispositivo"

    @property
    def available(self) -> bool:
        return bool(self.device)

    def set_error_callback(self, callback) -> None:
        self._on_error = callback

    # -- ciclo de vida del proceso ffmpeg ---------------------------------
    def _build_command(self, rotation: int) -> list[str]:
        vf = rotation_filter(rotation)
        read_opts = [
            "-hide_banner",
            "-loglevel",
            "error",
            "-fflags",
            "nobuffer",
            "-flags",
            "low_delay",
            "-analyzeduration",
            "0",
            "-probesize",
            "32",
            "-f",
            "h264",
            "-i",
            "pipe:0",
            "-an",
            "-vf",
            vf,
        ]
        if self.test_sink:
            suffix = self.test_sink.lower()
            if suffix.endswith((".jpg", ".jpeg")):
                return [FFMPEG, *read_opts, "-f", "image2", "-update", "1", "-q:v", "4", "-y", self.test_sink]
            return [FFMPEG, *read_opts, "-f", "rawvideo", "-pix_fmt", "yuv420p", "-y", self.test_sink]
        if not self.device:
            raise VideoError("No hay cámara virtual v4l2loopback disponible")
        return [FFMPEG, *read_opts, "-vcodec", "rawvideo", "-pix_fmt", "yuv420p", "-f", "v4l2", self.device]

    async def start(self, rotation: int = 0) -> None:
        await self.stop()
        if not self.test_sink:
            self.detect(fallback=True)
        if not self.device:
            raise VideoError(self.last_error or "v4l2loopback no está disponible")
        cmd = self._build_command(rotation)
        self._rotation = rotation
        self._stopping = False
        self._stderr_tail.clear()
        self._queue = asyncio.Queue(maxsize=8)
        try:
            self.proc = await asyncio.create_subprocess_exec(
                *cmd,
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.DEVNULL,
                stderr=asyncio.subprocess.PIPE,
                limit=64 * 1024,
            )
        except OSError as exc:
            raise VideoError(f"No se pudo iniciar ffmpeg: {exc}") from exc
        self.running = True
        self.accepting = False
        self.started_at = time.monotonic()
        self._writer_task = asyncio.create_task(self._writer_loop(), name="pocketlink-video-writer")
        self._stderr_task = asyncio.create_task(self._stderr_loop(), name="pocketlink-video-stderr")
        self._monitor_task = asyncio.create_task(self._monitor(), name="pocketlink-video-monitor")
        # Si ffmpeg no puede abrir el dispositivo sale casi de inmediato.
        await asyncio.sleep(0.06)
        if self.proc.returncode is not None and not self._stopping:
            await asyncio.sleep(0.02)
            msg = self._error_text()
            self.running = False
            raise VideoError(msg or "ffmpeg terminó al iniciar la cámara virtual")
        log.info("Cámara virtual iniciada (%s, rotación %s°)", self.description(), rotation)

    async def _writer_loop(self) -> None:
        assert self._queue is not None and self.proc is not None and self.proc.stdin is not None
        stdin = self.proc.stdin
        try:
            while True:
                item = await self._queue.get()
                if item is None:
                    break
                stdin.write(item)
                await stdin.drain()
        except (BrokenPipeError, ConnectionResetError, asyncio.CancelledError):
            pass
        except Exception as exc:  # noqa: BLE001
            log.debug("Escritor de vídeo detenido: %s", exc)
        finally:
            with contextlib.suppress(Exception):
                stdin.close()

    async def _stderr_loop(self) -> None:
        assert self.proc is not None and self.proc.stderr is not None
        try:
            while True:
                line = await self.proc.stderr.readline()
                if not line:
                    break
                text = line.decode("utf-8", errors="replace").strip()
                if text:
                    self._stderr_tail.append(text)
                    if len(self._stderr_tail) > 8:
                        self._stderr_tail.pop(0)
                    log.debug("ffmpeg: %s", text)
        except (asyncio.CancelledError, Exception):
            pass

    def _error_text(self) -> str:
        if not self._stderr_tail:
            return "ffmpeg no pudo iniciar la salida de vídeo"
        msg = self._stderr_tail[-1]
        # Traduce los errores más comunes de ffmpeg a algo accionable.
        low = msg.lower()
        if "no such file" in low or "cannot open" in low:
            return f"No se pudo abrir la cámara virtual ({msg})"
        if "busy" in low or "resource temporarily unavailable" in low:
            return f"La cámara virtual está ocupada ({msg})"
        return f"ffmpeg: {msg}"

    async def _monitor(self) -> None:
        proc = self.proc
        if proc is None:
            return
        try:
            rc = await proc.wait()
        except asyncio.CancelledError:
            return
        await asyncio.sleep(0.05)
        if self._stopping or proc is not self.proc:
            return
        self.running = False
        self.last_error = self._error_text()
        log.warning("ffmpeg terminó inesperadamente (rc=%s): %s", rc, self.last_error)
        if self._on_error:
            with contextlib.suppress(Exception):
                self._on_error(self.last_error)

    def feed(self, payload: bytes, keyframe: bool = False) -> bool:
        """Encola un fotograma H.264. Devuelve False si se descartó por saturación."""
        if not self.running or self._queue is None:
            return False
        try:
            self._queue.put_nowait(payload)
            return True
        except asyncio.QueueFull:
            # En saturación tiramos fotogramas viejos; un keyframe siempre pasa.
            if keyframe:
                while not self._queue.empty():
                    with contextlib.suppress(asyncio.QueueEmpty):
                        self._queue.get_nowait()
                with contextlib.suppress(asyncio.QueueFull):
                    self._queue.put_nowait(payload)
                    return True
            return False

    async def stop(self) -> None:
        self._stopping = True
        self.running = False
        proc = self.proc
        self.proc = None
        tasks = [t for t in (self._writer_task, self._stderr_task, self._monitor_task) if t]
        self._writer_task = self._stderr_task = self._monitor_task = None
        if self._queue is not None:
            with contextlib.suppress(asyncio.QueueFull):
                self._queue.put_nowait(None)
        if proc is not None:
            if proc.stdin is not None:
                with contextlib.suppress(Exception):
                    proc.stdin.close()
            try:
                await asyncio.wait_for(proc.wait(), timeout=1.5)
            except asyncio.TimeoutError:
                with contextlib.suppress(ProcessLookupError):
                    proc.terminate()
                try:
                    await asyncio.wait_for(proc.wait(), timeout=1.0)
                except asyncio.TimeoutError:
                    with contextlib.suppress(ProcessLookupError):
                        proc.kill()
                    with contextlib.suppress(Exception):
                        await proc.wait()
        for task in tasks:
            if task is not asyncio.current_task():
                task.cancel()
        for task in tasks:
            if task is not asyncio.current_task():
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await task
        self._queue = None
