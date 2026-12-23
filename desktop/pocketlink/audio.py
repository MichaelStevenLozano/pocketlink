"""Micrófono virtual vía PipeWire/PulseAudio (module-pipe-source).

No depende de pactl ni de librerías Python externas: habla con libpulse mediante ctypes.
El módulo permanece cargado mientras el daemon está abierto; cuando el micrófono del
teléfono no transmite, la fuente simplemente queda en silencio.
"""

from __future__ import annotations

import array
import ctypes
import ctypes.util
import fcntl
import logging
import math
import os
import time
from pathlib import Path

from .config import runtime_dir

log = logging.getLogger("pocketlink.audio")

SOURCE_NAME = "PocketLink_Mic"
FIFO_NAME = "mic.fifo"
MODULE_IDX_FILE = "audio_module.idx"

# Constantes de libpulse
_PA_CONTEXT_READY = 4
_PA_CONTEXT_FAILED = 5
_PA_CONTEXT_TERMINATED = 6
_PA_OPERATION_DONE = 1
_F_SETPIPE_SZ = 1031


class AudioError(RuntimeError):
    pass


class _PulseClient:
    """Cliente mínimo de libpulse para cargar/descargar módulos del servidor de sonido."""

    def __init__(self) -> None:
        lib_name = ctypes.util.find_library("pulse") or "libpulse.so.0"
        self.lib = ctypes.CDLL(lib_name)
        L = self.lib
        L.pa_mainloop_new.restype = ctypes.c_void_p
        L.pa_mainloop_get_api.argtypes = [ctypes.c_void_p]
        L.pa_mainloop_get_api.restype = ctypes.c_void_p
        L.pa_mainloop_iterate.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.POINTER(ctypes.c_int)]
        L.pa_mainloop_iterate.restype = ctypes.c_int
        L.pa_mainloop_free.argtypes = [ctypes.c_void_p]
        L.pa_context_new.argtypes = [ctypes.c_void_p, ctypes.c_char_p]
        L.pa_context_new.restype = ctypes.c_void_p
        L.pa_context_connect.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_int, ctypes.c_void_p]
        L.pa_context_connect.restype = ctypes.c_int
        L.pa_context_get_state.argtypes = [ctypes.c_void_p]
        L.pa_context_get_state.restype = ctypes.c_int
        L.pa_context_set_state_callback.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p]
        L.pa_context_load_module.argtypes = [
            ctypes.c_void_p,
            ctypes.c_char_p,
            ctypes.c_char_p,
            ctypes.c_void_p,
            ctypes.c_void_p,
        ]
        L.pa_context_load_module.restype = ctypes.c_void_p
        L.pa_context_unload_module.argtypes = [ctypes.c_void_p, ctypes.c_uint32, ctypes.c_void_p, ctypes.c_void_p]
        L.pa_context_unload_module.restype = ctypes.c_void_p
        L.pa_operation_get_state.argtypes = [ctypes.c_void_p]
        L.pa_operation_get_state.restype = ctypes.c_int
        L.pa_operation_unref.argtypes = [ctypes.c_void_p]
        L.pa_context_disconnect.argtypes = [ctypes.c_void_p]
        L.pa_context_unref.argtypes = [ctypes.c_void_p]

        self._ml = ctypes.c_void_p(L.pa_mainloop_new())
        if not self._ml:
            raise AudioError("No se pudo crear el bucle de libpulse")
        api = L.pa_mainloop_get_api(self._ml)
        self._ctx = ctypes.c_void_p(L.pa_context_new(api, b"PocketLink"))
        if not self._ctx:
            L.pa_mainloop_free(self._ml)
            self._ml = None
            raise AudioError("No se pudo crear el contexto de libpulse")
        self._ctx_state = -1

        # Callback de estado: guardamos el estado para no depender de la API C.
        self._state_cb = ctypes.CFUNCTYPE(None, ctypes.c_void_p, ctypes.c_void_p)(self._on_state)
        L.pa_context_set_state_callback(self._ctx, ctypes.cast(self._state_cb, ctypes.c_void_p), None)
        if L.pa_context_connect(self._ctx, None, 0, None) < 0:
            raise AudioError("No se pudo conectar con PipeWire/PulseAudio")
        try:
            self._wait(lambda: self._ctx_state in (_PA_CONTEXT_READY, _PA_CONTEXT_FAILED, _PA_CONTEXT_TERMINATED), 3.0)
        except AudioError:
            self.close()
            raise
        if self._ctx_state != _PA_CONTEXT_READY:
            self.close()
            raise AudioError("PipeWire/PulseAudio no está disponible")

    def _on_state(self, _ctx, _data) -> None:  # pragma: no cover - callback C
        try:
            self._ctx_state = int(self.lib.pa_context_get_state(self._ctx))
        except Exception:
            pass

    def _pump(self) -> None:
        ret = ctypes.c_int(0)
        self.lib.pa_mainloop_iterate(self._ml, 0, ctypes.byref(ret))
        ret2 = ctypes.c_int(0)
        # El segundo bucle despacha los callbacks pendientes sin bloquear.
        self.lib.pa_mainloop_iterate(self._ml, 0, ctypes.byref(ret2))

    def _wait(self, predicate, timeout: float) -> None:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            self._pump()
            if predicate():
                return
            time.sleep(0.005)
        raise AudioError("Tiempo de espera agotado hablando con PipeWire/PulseAudio")

    def load_module(self, name: str, args: str) -> int:
        result: dict[str, int] = {}

        def _cb(_ctx, idx, _data):
            result["idx"] = int(idx)

        cb = ctypes.CFUNCTYPE(None, ctypes.c_void_p, ctypes.c_uint32, ctypes.c_void_p)(_cb)
        op = self.lib.pa_context_load_module(
            self._ctx, name.encode(), args.encode(), ctypes.cast(cb, ctypes.c_void_p), None
        )
        if not op:
            raise AudioError("PipeWire rechazó la carga del módulo de audio")
        try:
            self._wait(lambda: "idx" in result or self.lib.pa_operation_get_state(op) == 2, 4.0)
        finally:
            self.lib.pa_operation_unref(op)
        idx = result.get("idx", 0xFFFFFFFF)
        if idx == 0xFFFFFFFF:
            raise AudioError("No se pudo crear la fuente de audio virtual")
        return idx

    def unload_module(self, idx: int) -> bool:
        result: dict[str, bool] = {}

        def _cb(_ctx, success, _data):
            result["ok"] = bool(success)

        cb = ctypes.CFUNCTYPE(None, ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p)(_cb)
        op = self.lib.pa_context_unload_module(self._ctx, idx, ctypes.cast(cb, ctypes.c_void_p), None)
        if not op:
            return False
        try:
            self._wait(lambda: "ok" in result or self.lib.pa_operation_get_state(op) == 2, 2.0)
        except AudioError:
            return False
        finally:
            self.lib.pa_operation_unref(op)
        return bool(result.get("ok"))

    def close(self) -> None:
        if getattr(self, "_ctx", None):
            try:
                self.lib.pa_context_disconnect(self._ctx)
            except Exception:
                pass
            self.lib.pa_context_unref(self._ctx)
            self._ctx = None
        if getattr(self, "_ml", None):
            self.lib.pa_mainloop_free(self._ml)
            self._ml = None


class AudioSink:
    """Fuente virtual 'PocketLink_Mic' respaldada por un FIFO PCM s16le mono."""

    def __init__(self, rate: int = 48000) -> None:
        self.rate = rate
        self.fifo_path = runtime_dir() / FIFO_NAME
        self.idx_path = runtime_dir() / MODULE_IDX_FILE
        self.module_index: int | None = None
        self.fd: int | None = None
        self.ready = False
        self.error: str | None = None
        self._pending = bytearray()

    def start(self) -> bool:
        self.ready = False
        self.error = None
        try:
            runtime_dir().mkdir(parents=True, exist_ok=True)
            client = _PulseClient()
            try:
                # Limpia un módulo huérfano de una ejecución anterior.
                if self.idx_path.exists():
                    try:
                        stale = int(self.idx_path.read_text().strip())
                        client.unload_module(stale)
                    except (ValueError, AudioError):
                        pass
                if self.fifo_path.exists():
                    try:
                        self.fifo_path.unlink()
                    except OSError:
                        pass
                os.mkfifo(self.fifo_path, 0o600)
                args = (
                    f"source_name={SOURCE_NAME} file={self.fifo_path} "
                    f"format=s16le rate={self.rate} channels=1"
                )
                self.module_index = client.load_module("module-pipe-source", args)
                self.idx_path.write_text(str(self.module_index))
            finally:
                client.close()
            # O_RDWR mantiene ambos extremos abiertos (evita EOF cuando no hay datos).
            self.fd = os.open(self.fifo_path, os.O_RDWR | os.O_NONBLOCK)
            try:
                fcntl.fcntl(self.fd, _F_SETPIPE_SZ, 16384)  # ~85 ms de cola a 48 kHz
            except OSError:
                pass
            self.ready = True
            log.info("Micrófono virtual listo: %s (módulo %s)", SOURCE_NAME, self.module_index)
            return True
        except Exception as exc:  # noqa: BLE001
            self.error = str(exc)
            log.warning("No se pudo crear el micrófono virtual: %s", exc)
            self._cleanup_fd()
            return False

    def write_pcm(self, pcm: bytes) -> None:
        """Escribe PCM sin bloquear; si PipeWire va atrasado, descarta audio viejo."""
        if not self.ready or self.fd is None or not pcm:
            return
        self._pending.extend(pcm)
        # Nunca acumular más de ~100 ms (9600 bytes): mejor perder audio que latencia.
        if len(self._pending) > 9600:
            drop = len(self._pending) - 4800
            drop -= drop % 2
            del self._pending[:drop]
        while self._pending:
            try:
                written = os.write(self.fd, bytes(self._pending))
            except BlockingIOError:
                break
            except OSError as exc:
                log.debug("Error escribiendo al FIFO de audio: %s", exc)
                break
            if written <= 0:
                break
            del self._pending[:written]

    @staticmethod
    def level_from_pcm(pcm: bytes) -> float:
        """Nivel aproximado 0..1 (RMS) para el medidor de la interfaz."""
        if len(pcm) < 2:
            return 0.0
        samples = array.array("h")
        samples.frombytes(pcm[: len(pcm) - (len(pcm) % 2)])
        if os.sys.byteorder != "little":  # pragma: no cover
            samples.byteswap()
        # Una de cada cuatro muestras basta para un vúmetro y cuesta muy poco.
        step = samples[::4]
        if not step:
            return 0.0
        rms = math.sqrt(sum(s * s for s in step) / len(step)) / 32768.0
        return max(0.0, min(1.0, rms * 4.0))

    def _cleanup_fd(self) -> None:
        if self.fd is not None:
            try:
                os.close(self.fd)
            except OSError:
                pass
            self.fd = None
        self._pending.clear()

    def close(self) -> None:
        self._cleanup_fd()
        if self.module_index is not None:
            try:
                client = _PulseClient()
                try:
                    client.unload_module(self.module_index)
                finally:
                    client.close()
            except Exception as exc:  # noqa: BLE001
                log.debug("No se pudo descargar el módulo de audio: %s", exc)
            self.module_index = None
        try:
            self.idx_path.unlink(missing_ok=True)
        except OSError:
            pass
        self.ready = False
