"""Cámara virtual: H.264 del teléfono -> ffmpeg -> v4l2loopback (o archivo de prueba).

Arquitectura para v4l2loopback:
  decodificador ffmpeg (H.264 -> raw yuv420p 1280x720 con rotación/escala)
      | tubería de fotogramas completos
      v
  sumidero ffmpeg persistente (rawvideo -> /dev/video10)

El sumidero se abre una sola vez al activar la cámara y permanece abierto hasta apagarla.
Así, al girar el teléfono o cambiar de lente solo se reinicia el decodificador y las
aplicaciones que están usando la webcam (Discord, navegador, OBS…) no pierden el dispositivo.
"""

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
FRAME_BYTES = OUT_W * OUT_H * 3 // 2  # yuv420p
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
    """Gestiona los procesos ffmpeg que alimentan la cámara virtual.

    ``POCKETLINK_VIDEO_SINK`` permite usar un archivo (.jpg o .yuv) en pruebas y
    desarrollo cuando no hay v4l2loopback disponible.
    """

    def __init__(self, preferred_device: str | None = None, test_sink: str | None = None) -> None:
        self.preferred_device = preferred_device or None
        self.test_sink = test_sink if test_sink is not None else os.environ.get("POCKETLINK_VIDEO_SINK")
        self.device: str | None = None
        self.last_error: str | None = None
        self.proc: asyncio.subprocess.Process | None = None
        self._sink_proc: asyncio.subprocess.Process | None = None
        self._queue: asyncio.Queue[bytes | None] | None = None
        self._writer_task: asyncio.Task | None = None
        self._stderr_task: asyncio.Task | None = None
        self._monitor_task: asyncio.Task | None = None
        self._pump_task: asyncio.Task | None = None
        self._sink_stderr_task: asyncio.Task | None = None
        self._sink_monitor_task: asyncio.Task | None = None
        self._stderr_tail: list[str] = []
        self._decoder_stderr_tail: list[str] = []
        self._sink_stderr_tail: list[str] = []
        self._stopping = False
        self._rotation = 0
        self._on_error = None
        self._dump_file = None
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

    # -- comandos ffmpeg ---------------------------------------------------
    def _decoder_options(self, rotation: int) -> list[str]:
        return [
            FFMPEG,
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
            # La entrada es H.264 crudo por tubería: fijamos 30 fps para que ffmpeg no
            # descarte fotogramas por una estimación de cadencia errónea (causa original
            # de que la webcam no entregara imagen a Discord).
            "-framerate",
            "30",
            "-f",
            "h264",
            "-i",
            "pipe:0",
            "-an",
            "-vf",
            rotation_filter(rotation),
            "-fps_mode",
            "passthrough",
        ]

    def _build_test_command(self, rotation: int) -> list[str]:
        base = self._decoder_options(rotation)
        suffix = (self.test_sink or "").lower()
        if suffix.endswith((".jpg", ".jpeg")):
            return [*base, "-f", "image2", "-update", "1", "-q:v", "4", "-y", self.test_sink]
        return [*base, "-f", "rawvideo", "-pix_fmt", "yuv420p", "-y", self.test_sink]

    def _build_sink_command(self) -> list[str]:
        if not self.device:
            raise VideoError("No hay cámara virtual v4l2loopback disponible")
        return [
            FFMPEG,
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            "rawvideo",
            "-pix_fmt",
            "yuv420p",
            "-video_size",
            f"{OUT_W}x{OUT_H}",
            "-framerate",
            "30",
            "-i",
            "pipe:0",
            "-an",
            "-fps_mode",
            "passthrough",
            "-vcodec",
            "rawvideo",
            "-pix_fmt",
            "yuv420p",
            "-f",
            "v4l2",
            self.device,
        ]

    # -- ciclo de vida -----------------------------------------------------
    async def start(self, rotation: int = 0) -> None:
        self._rotation = rotation
        if self.test_sink:
            await self.stop()
            await self._start_test_sink(rotation)
            return
        if not self.device:
            self.detect(fallback=True)
        if not self.device:
            raise VideoError(self.last_error or "v4l2loopback no está disponible")
        self._stopping = False
        # Solo reiniciamos el decodificador; el sumidero v4l2 sigue abierto si ya lo estaba.
        await self._stop_decoder()
        self._decoder_stderr_tail.clear()
        self._queue = asyncio.Queue(maxsize=8)
        try:
            await self._ensure_sink()
        except VideoError:
            self._queue = None
            raise
        cmd = self._decoder_options(rotation) + ["-f", "rawvideo", "-pix_fmt", "yuv420p", "pipe:1"]
        try:
            proc = await asyncio.create_subprocess_exec(
                *cmd,
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                limit=64 * 1024,
            )
        except OSError as exc:
            await self._stop_sink()
            raise VideoError(f"No se pudo iniciar ffmpeg: {exc}") from exc
        self.proc = proc
        self.running = True
        self.accepting = False
        self.started_at = time.monotonic()
        self._writer_task = asyncio.create_task(self._writer_loop(proc, self._queue), name="pocketlink-video-writer")
        self._stderr_task = asyncio.create_task(
            self._stderr_loop(proc, self._decoder_stderr_tail), name="pocketlink-video-stderr"
        )
        self._pump_task = asyncio.create_task(self._pump_loop(proc), name="pocketlink-video-pump")
        self._monitor_task = asyncio.create_task(self._monitor_decoder(proc), name="pocketlink-video-monitor")
        # Si ffmpeg no puede abrir la entrada sale casi de inmediato.
        await asyncio.sleep(0.06)
        if proc.returncode is not None and not self._stopping:
            await asyncio.sleep(0.02)
            msg = self._decoder_error_text() or "ffmpeg terminó al iniciar la cámara virtual"
            await self._stop_decoder()
            await self._stop_sink()
            self.running = False
            raise VideoError(msg)
        self._open_dump()
        log.info("Cámara virtual iniciada (%s, rotación %s°)", self.description(), rotation)

    async def _start_test_sink(self, rotation: int) -> None:
        self._stopping = False
        self._stderr_tail.clear()
        self._decoder_stderr_tail.clear()
        self._queue = asyncio.Queue(maxsize=8)
        cmd = self._build_test_command(rotation)
        try:
            proc = await asyncio.create_subprocess_exec(
                *cmd,
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.DEVNULL,
                stderr=asyncio.subprocess.PIPE,
                limit=64 * 1024,
            )
        except OSError as exc:
            self._queue = None
            raise VideoError(f"No se pudo iniciar ffmpeg: {exc}") from exc
        self.proc = proc
        self.running = True
        self.accepting = False
        self.started_at = time.monotonic()
        self._writer_task = asyncio.create_task(self._writer_loop(proc, self._queue), name="pocketlink-video-writer")
        self._stderr_task = asyncio.create_task(
            self._stderr_loop(proc, self._stderr_tail), name="pocketlink-video-stderr"
        )
        self._monitor_task = asyncio.create_task(self._monitor_test(proc), name="pocketlink-video-monitor")
        await asyncio.sleep(0.06)
        if proc.returncode is not None and not self._stopping:
            await asyncio.sleep(0.02)
            msg = self._error_text(self._stderr_tail) or "ffmpeg terminó al iniciar la cámara virtual"
            self.running = False
            await self._stop_decoder()
            raise VideoError(msg)
        self._open_dump()
        log.info("Cámara virtual iniciada (%s, rotación %s°)", self.description(), rotation)

    def _open_dump(self) -> None:
        dump_path = os.environ.get("POCKETLINK_DUMP_H264")
        if dump_path and self._dump_file is None:
            try:
                self._dump_file = open(dump_path, "ab")
            except OSError:
                self._dump_file = None

    # -- sumidero v4l2 persistente ----------------------------------------
    async def _ensure_sink(self) -> None:
        proc = self._sink_proc
        if proc is not None and proc.returncode is None and proc.stdin is not None:
            return
        await self._stop_sink()
        cmd = self._build_sink_command()
        try:
            proc = await asyncio.create_subprocess_exec(
                *cmd,
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.DEVNULL,
                stderr=asyncio.subprocess.PIPE,
                limit=64 * 1024,
            )
        except OSError as exc:
            raise VideoError(f"No se pudo iniciar la salida v4l2: {exc}") from exc
        self._sink_proc = proc
        self._sink_stderr_task = asyncio.create_task(
            self._stderr_loop(proc, self._sink_stderr_tail), name="pocketlink-video-sink-stderr"
        )
        self._sink_monitor_task = asyncio.create_task(self._monitor_sink(proc), name="pocketlink-video-sink-monitor")
        await asyncio.sleep(0.06)
        if proc.returncode is not None:
            msg = self._sink_error_text() or "v4l2loopback rechazó la cámara virtual"
            self._sink_proc = None
            raise VideoError(msg)

    async def _pump_loop(self, proc: asyncio.subprocess.Process) -> None:
        sink = self._sink_proc
        if sink is None or sink.stdin is None or proc.stdout is None:
            return
        stdin = sink.stdin
        out = proc.stdout
        try:
            while True:
                try:
                    frame = await out.readexactly(FRAME_BYTES)
                except (asyncio.IncompleteReadError, ConnectionResetError):
                    # El decodificador se detuvo (cambio de rotación o fin): descartamos
                    # el fotograma parcial para no desalinear el sumidero.
                    break
                stdin.write(frame)
                await stdin.drain()
        except (BrokenPipeError, ConnectionResetError, asyncio.CancelledError):
            pass
        except Exception as exc:  # noqa: BLE001
            log.debug("Bomba de vídeo detenida: %s", exc)

    # -- lectura de entrada / stderr --------------------------------------
    async def _writer_loop(self, proc: asyncio.subprocess.Process, queue: asyncio.Queue[bytes | None]) -> None:
        if proc.stdin is None:
            return
        stdin = proc.stdin
        try:
            while True:
                item = await queue.get()
                if item is None:
                    break
                if self._dump_file is not None:
                    self._dump_file.write(item)
                    self._dump_file.flush()
                stdin.write(item)
                await stdin.drain()
        except (BrokenPipeError, ConnectionResetError, asyncio.CancelledError):
            pass
        except Exception as exc:  # noqa: BLE001
            log.debug("Escritor de vídeo detenido: %s", exc)
        finally:
            with contextlib.suppress(Exception):
                stdin.close()

    async def _stderr_loop(self, proc: asyncio.subprocess.Process, tail: list[str]) -> None:
        if proc.stderr is None:
            return
        try:
            while True:
                line = await proc.stderr.readline()
                if not line:
                    break
                text = line.decode("utf-8", errors="replace").strip()
                if text:
                    tail.append(text)
                    if len(tail) > 8:
                        tail.pop(0)
                    log.debug("ffmpeg: %s", text)
        except (asyncio.CancelledError, Exception):
            pass

    def _error_text(self, tail: list[str]) -> str | None:
        if not tail:
            return None
        msg = tail[-1]
        low = msg.lower()
        if "no such file" in low or "cannot open" in low:
            return f"No se pudo abrir la cámara virtual ({msg})"
        if "busy" in low or "resource temporarily unavailable" in low:
            return f"La cámara virtual está ocupada ({msg})"
        return f"ffmpeg: {msg}"

    def _decoder_error_text(self) -> str | None:
        return self._error_text(self._decoder_stderr_tail)

    def _sink_error_text(self) -> str | None:
        return self._error_text(self._sink_stderr_tail)

    # -- monitores ---------------------------------------------------------
    async def _monitor_decoder(self, proc: asyncio.subprocess.Process) -> None:
        try:
            await proc.wait()
        except asyncio.CancelledError:
            return
        await asyncio.sleep(0.05)
        if self._stopping or proc is not self.proc:
            return
        self.running = False
        self.last_error = (
            self._decoder_error_text()
            or (self._sink_error_text() if self._sink_proc is None or self._sink_proc.returncode is not None else None)
            or "ffmpeg no pudo continuar con la salida de vídeo"
        )
        log.warning("Decodificador de vídeo terminó inesperadamente: %s", self.last_error)
        if self._on_error:
            with contextlib.suppress(Exception):
                self._on_error(self.last_error)

    async def _monitor_test(self, proc: asyncio.subprocess.Process) -> None:
        try:
            await proc.wait()
        except asyncio.CancelledError:
            return
        await asyncio.sleep(0.05)
        if self._stopping or proc is not self.proc:
            return
        self.running = False
        self.last_error = self._error_text(self._stderr_tail) or "ffmpeg terminó inesperadamente"
        log.warning("Salida de vídeo de prueba terminó: %s", self.last_error)
        if self._on_error:
            with contextlib.suppress(Exception):
                self._on_error(self.last_error)

    async def _monitor_sink(self, proc: asyncio.subprocess.Process) -> None:
        try:
            await proc.wait()
        except asyncio.CancelledError:
            return
        await asyncio.sleep(0.04)
        if self._stopping or proc is not self._sink_proc:
            return
        self.running = False
        self.last_error = self._sink_error_text() or "La cámara virtual v4l2loopback se cerró"
        log.warning("Sumidero v4l2 terminó inesperadamente: %s", self.last_error)
        if self._on_error:
            with contextlib.suppress(Exception):
                self._on_error(self.last_error)

    # -- alimentación ------------------------------------------------------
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

    # -- parada ------------------------------------------------------------
    async def _stop_decoder(self) -> None:
        proc = self.proc
        self.proc = None
        queue = self._queue
        tasks = [t for t in (self._writer_task, self._stderr_task, self._monitor_task, self._pump_task) if t]
        self._writer_task = self._stderr_task = self._monitor_task = self._pump_task = None
        if queue is not None:
            with contextlib.suppress(asyncio.QueueFull):
                queue.put_nowait(None)
        if proc is not None:
            if proc.stdin is not None:
                with contextlib.suppress(Exception):
                    proc.stdin.close()
            try:
                await asyncio.wait_for(proc.wait(), timeout=1.0)
            except asyncio.TimeoutError:
                with contextlib.suppress(ProcessLookupError):
                    proc.terminate()
                try:
                    await asyncio.wait_for(proc.wait(), timeout=0.8)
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

    async def _stop_sink(self) -> None:
        proc = self._sink_proc
        self._sink_proc = None
        tasks = [t for t in (self._sink_stderr_task, self._sink_monitor_task) if t]
        self._sink_stderr_task = self._sink_monitor_task = None
        if proc is not None:
            if proc.stdin is not None:
                with contextlib.suppress(Exception):
                    proc.stdin.close()
            try:
                await asyncio.wait_for(proc.wait(), timeout=1.2)
            except asyncio.TimeoutError:
                with contextlib.suppress(ProcessLookupError):
                    proc.terminate()
                try:
                    await asyncio.wait_for(proc.wait(), timeout=0.8)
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

    async def stop(self) -> None:
        self._stopping = True
        self.running = False
        self.accepting = False
        await self._stop_decoder()
        await self._stop_sink()
        if self._dump_file is not None:
            with contextlib.suppress(Exception):
                self._dump_file.close()
            self._dump_file = None
