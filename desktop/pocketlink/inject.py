"""Inserción de texto dictado en cualquier ventana de Linux.

Estrategia sin root ni diálogos del portal:
  1. Copiamos el fragmento al portapapeles (xclip o, si no existe, wl-copy).
  2. Creamos un teclado virtual con /dev/uinput (el usuario de la sesión suele tener
     acceso vía ACL de logind) y pulsamos Ctrl+V (o Ctrl+Shift+V si se configura).
Al finalizar el dictado se restaura el portapapeles anterior.
"""

from __future__ import annotations

import fcntl
import logging
import os
import queue
import shutil
import struct
import subprocess
import threading
import time
from typing import Callable

log = logging.getLogger("pocketlink.inject")

# Constantes de linux/uinput.h
_UI_DEV_CREATE = 0x5501
_UI_DEV_DESTROY = 0x5502
_UI_SET_EVBIT = 0x40045564
_UI_SET_KEYBIT = 0x40045565
_EV_SYN = 0x00
_EV_KEY = 0x01
_SYN_REPORT = 0x00
_UI_DEV_SETUP = (1 << 30) | (92 << 16) | (ord("U") << 8) | 3

# Códigos evdev (linux/input-event-codes.h)
KEY_BACKSPACE = 14
KEY_LEFTCTRL = 29
KEY_LEFTSHIFT = 42
KEY_V = 47

_KEY_NAMES = {"ctrl": KEY_LEFTCTRL, "shift": KEY_LEFTSHIFT, "v": KEY_V}


class InjectionError(RuntimeError):
    pass


def uinput_available() -> bool:
    return os.path.exists("/dev/uinput") and os.access("/dev/uinput", os.R_OK | os.W_OK)


class Clipboard:
    """Portapapeles de texto con xclip (X11/XWayland) o wl-clipboard (Wayland).

    En GNOME Wayland se prefiere xclip aunque exista wl-copy: cada invocación de
    wl-copy como cliente Wayland nuevo hace que GNOME Shell 50 ejecute una
    operación de apilado inválida (``meta_window_set_stack_position_no_sync``)
    que se traduce en parpadeo del dock. xclip pasa por el puente de XWayland y
    el portapapeles sigue siendo visible para las apps Wayland (probado con
    wl-paste), sin ese parpadeo.
    """

    def __init__(self) -> None:
        self.tool: str | None = None
        self._kind: str | None = None
        if shutil.which("xclip") and os.environ.get("DISPLAY"):
            self.tool = "xclip"
            self._kind = "x11"
        elif os.environ.get("WAYLAND_DISPLAY") and shutil.which("wl-copy") and shutil.which("wl-paste"):
            self.tool = "wl-clipboard"
            self._kind = "wayland"

    @property
    def available(self) -> bool:
        return self._kind is not None

    def set_text(self, text: str) -> None:
        data = text.encode("utf-8")
        if self._kind == "wayland":
            cmd = ["wl-copy"]
        elif self._kind == "x11":
            cmd = ["xclip", "-selection", "clipboard", "-in"]
        else:
            raise InjectionError("No hay herramienta de portapapeles (xclip o wl-copy)")
        try:
            proc = subprocess.run(
                cmd,
                input=data,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=3,
                check=False,
            )
        except (OSError, subprocess.TimeoutExpired) as exc:
            raise InjectionError(f"No se pudo escribir el portapapeles: {exc}") from exc
        if proc.returncode != 0:
            raise InjectionError(f"{cmd[0]} terminó con código {proc.returncode}")

    def get_text(self, timeout: float = 1.0) -> str | None:
        """Devuelve el texto del portapapeles o None si no se pudo leer."""
        if self._kind == "wayland":
            cmd = ["wl-paste", "--no-newline"]
        elif self._kind == "x11":
            cmd = ["xclip", "-selection", "clipboard", "-out"]
        else:
            return None
        try:
            proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=timeout, check=False)
        except (OSError, subprocess.TimeoutExpired):
            return None
        if proc.returncode != 0:
            return None
        try:
            return proc.stdout.decode("utf-8")
        except UnicodeDecodeError:
            return None


class UInputKeyboard:
    """Teclado virtual creado dinámicamente en /dev/uinput."""

    def __init__(self, paste_shortcut: str = "ctrl+v", device_name: str = "PocketLink Virtual Keyboard") -> None:
        self.paste_shortcut = paste_shortcut
        self.device_name = device_name
        self.fd: int | None = None
        self._paste_codes = self._parse_shortcut(paste_shortcut)

    @staticmethod
    def _parse_shortcut(spec: str) -> list[int]:
        parts = [p.strip().lower() for p in spec.replace(" ", "").split("+") if p.strip()]
        codes = [_KEY_NAMES.get(p) for p in parts]
        if not codes or any(c is None for c in codes) or codes[-1] != KEY_V:
            raise InjectionError(f"Atajo de pegado no soportado: {spec!r}")
        return [int(c) for c in codes]  # type: ignore[arg-type]

    def open(self) -> None:
        if self.fd is not None:
            return
        try:
            fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
        except OSError as exc:
            raise InjectionError(
                "Sin acceso a /dev/uinput. Comprueba que el módulo uinput está cargado "
                "y que tu usuario tiene permiso (ACL de la sesión o regla udev)."
            ) from exc
        try:
            fcntl.ioctl(fd, _UI_SET_EVBIT, _EV_KEY)
            for code in range(0, 128):
                fcntl.ioctl(fd, _UI_SET_KEYBIT, code)
            for code in (KEY_LEFTCTRL, KEY_LEFTSHIFT, KEY_V, KEY_BACKSPACE, 28, 57, 58):
                fcntl.ioctl(fd, _UI_SET_KEYBIT, code)
            setup = struct.pack(
                "<HHHH80sI",
                0x03,  # BUS_USB
                0x504C,  # vendor
                0x1209,  # product
                1,  # version
                self.device_name.encode("utf-8")[:79],
                0,
            )
            fcntl.ioctl(fd, _UI_DEV_SETUP, setup)
            fcntl.ioctl(fd, _UI_DEV_CREATE)
        except OSError as exc:
            os.close(fd)
            raise InjectionError(f"No se pudo crear el teclado virtual: {exc}") from exc
        self.fd = fd
        # udev necesita un instante para anunciar el dispositivo a la sesión.
        time.sleep(0.3)

    def _emit(self, events: list[tuple[int, int, int]]) -> None:
        if self.fd is None:
            raise InjectionError("El teclado virtual no está abierto")
        buf = bytearray()
        for typ, code, value in events:
            buf.extend(struct.pack("=qqHHi", 0, 0, typ, code, value))
        buf.extend(struct.pack("=qqHHi", 0, 0, _EV_SYN, _SYN_REPORT, 0))
        try:
            os.write(self.fd, buf)
        except OSError as exc:
            raise InjectionError(f"Error enviando eventos al teclado virtual: {exc}") from exc

    def press_combo(self, codes: list[int]) -> None:
        events: list[tuple[int, int, int]] = []
        for code in codes:
            events.append((_EV_KEY, code, 1))
        for code in reversed(codes):
            events.append((_EV_KEY, code, 0))
        self._emit(events)

    def paste(self) -> None:
        self.press_combo(self._paste_codes)

    def backspaces(self, count: int) -> None:
        if count <= 0:
            return
        for _ in range(count):
            self._emit([(_EV_KEY, KEY_BACKSPACE, 1), (_EV_KEY, KEY_BACKSPACE, 0)])
            time.sleep(0.004)

    def close(self) -> None:
        if self.fd is not None:
            try:
                fcntl.ioctl(self.fd, _UI_DEV_DESTROY)
            except OSError:
                pass
            try:
                os.close(self.fd)
            except OSError:
                pass
            self.fd = None

    def __del__(self):  # pragma: no cover - limpieza defensiva
        try:
            self.close()
        except Exception:
            pass


class DictationInjector:
    """Recibe actualizaciones de texto y las teclea en la ventana activa.

    Todo ocurre en un hilo propio para no bloquear el bucle asyncio del backend.
    """

    def __init__(
        self,
        on_state: Callable[[dict], None] | None = None,
        paste_shortcut: str = "ctrl+v",
        clipboard: Clipboard | None = None,
        keyboard_factory: Callable[[], UInputKeyboard] | None = None,
        clipboard_settle: float = 0.08,
        paste_settle: float = 0.26,
    ) -> None:
        self.on_state = on_state
        self.paste_shortcut = paste_shortcut
        self.clipboard = clipboard if clipboard is not None else Clipboard()
        self._keyboard_factory = keyboard_factory or (lambda: UInputKeyboard(paste_shortcut))
        # En Wayland el contenido de xclip llega al portapapeles nativo de forma
        # asíncrona, y una app puede tardar en leer el portapapeles después de
        # recibir Ctrl+V. Sin estas esperas, la siguiente actualización parcial
        # sustituye el portapapeles antes de que la app lo lea: pega el delta
        # equivocado y el texto se duplica o se borra parte del anterior.
        self.clipboard_settle = clipboard_settle
        self.paste_settle = paste_settle
        self._queue: queue.Queue[tuple[str, object]] = queue.Queue()
        self._deferred: tuple[str, object] | None = None
        self._thread: threading.Thread | None = None
        self._keyboard: UInputKeyboard | None = None
        self._keyboard_ready = False
        self._keyboard_error: str | None = None
        self._active = False
        self._injected = ""
        self._saved_clipboard: str | None = None
        self._stop_done = threading.Event()

    # -- API pública (hilo del backend) -----------------------------------
    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._thread = threading.Thread(target=self._run, name="pocketlink-inject", daemon=True)
        self._thread.start()

    def feed(self, text: str) -> None:
        self._queue.put(("update", text))

    def finish(self, text: str | None = None) -> None:
        self._queue.put(("finish", text))

    def cancel(self) -> None:
        self._queue.put(("cancel", None))

    def stop(self) -> None:
        if not self._thread:
            return
        self._queue.put(("close", None))
        self._thread.join(timeout=2.5)
        self._thread = None

    @property
    def ready(self) -> bool:
        return self._keyboard_ready and self.clipboard.available

    def wait_idle(self, timeout: float = 3.0) -> bool:
        """Espera a que la cola de inserción se vacíe (útil en pruebas y al cerrar)."""
        deadline = time.monotonic() + timeout
        while self._queue.unfinished_tasks and time.monotonic() < deadline:
            time.sleep(0.01)
        return self._queue.unfinished_tasks == 0

    @property
    def error(self) -> str | None:
        if self._keyboard_error:
            return self._keyboard_error
        if not self.clipboard.available:
            return "No se encontró xclip (X11/XWayland) ni wl-copy (Wayland)"
        return None

    def backend_description(self) -> str:
        board = "uinput"
        clip = "wl-copy" if self.clipboard.tool == "wl-clipboard" else (self.clipboard.tool or "sin portapapeles")
        return f"{board} + {clip} ({self.paste_shortcut})"

    # -- bucle del hilo ----------------------------------------------------
    def _next_command(self) -> tuple[str, object]:
        """Siguiente comando, fusionando actualizaciones parciales pendientes.

        Si el hilo va por detrás del dictado, solo importa la última actualización
        completa: aplicar las intermedias solo genera más pegados/retrocesos y
        aumenta el riesgo de desincronizar el texto de la ventana.
        """
        if self._deferred is not None:
            cmd, arg = self._deferred
            self._deferred = None
            return cmd, arg
        cmd, arg = self._queue.get()
        if cmd != "update":
            return cmd, arg
        while True:
            try:
                ncmd, narg = self._queue.get_nowait()
            except queue.Empty:
                break
            if ncmd == "update":
                arg = narg
                self._queue.task_done()
            else:
                self._deferred = (ncmd, narg)
                break
        return cmd, arg

    def _run(self) -> None:
        self._init_keyboard()
        while True:
            cmd, arg = self._next_command()
            try:
                if cmd == "update":
                    self._apply_text(str(arg), is_final=False)
                elif cmd == "finish":
                    if arg is not None and str(arg) != self._injected:
                        self._apply_text(str(arg), is_final=True)
                    self._end_session(cancel=False)
                elif cmd == "cancel":
                    self._end_session(cancel=True)
                elif cmd == "close":
                    self._end_session(cancel=False)
                    break
            except Exception as exc:  # noqa: BLE001
                log.warning("Fallo insertando texto: %s", exc)
                self._emit_state(error=str(exc), active=self._active)
                # No dejamos una sesión a medias.
                if cmd in ("finish", "cancel"):
                    self._end_session(cancel=False)
            finally:
                self._queue.task_done()
        if self._keyboard:
            self._keyboard.close()
            self._keyboard = None
        self._stop_done.set()

    def _init_keyboard(self) -> None:
        if self._keyboard is not None:
            return
        try:
            kb = self._keyboard_factory()
            kb.open()
            self._keyboard = kb
            self._keyboard_ready = True
            self._keyboard_error = None
        except Exception as exc:  # noqa: BLE001
            self._keyboard_ready = False
            self._keyboard_error = str(exc)
            log.warning("Teclado virtual no disponible: %s", exc)
        self._emit_state(error=self.error, active=self._active)

    def _ensure_keyboard(self) -> bool:
        if self._keyboard is None or not self._keyboard_ready:
            self._init_keyboard()
        if self._keyboard is None or not self._keyboard_ready:
            raise InjectionError(self._keyboard_error or "Teclado virtual no disponible")
        if not self.clipboard.available:
            raise InjectionError("No hay herramienta de portapapeles (xclip o wl-copy)")
        return True

    def _apply_text(self, text: str, *, is_final: bool) -> None:
        if not self._active:
            self._ensure_keyboard()
            self._saved_clipboard = self.clipboard.get_text()
            self._injected = ""
            self._active = True
            self._emit_state(error=None, active=True)
        previous = self._injected
        prefix = 0
        limit = min(len(previous), len(text))
        while prefix < limit and previous[prefix] == text[prefix]:
            prefix += 1
        removed = len(previous) - prefix
        delta = text[prefix:]
        assert self._keyboard is not None
        if removed:
            self._keyboard.backspaces(removed)
            time.sleep(0.015)
        if delta:
            self.clipboard.set_text(delta)
            if self.clipboard_settle > 0:
                time.sleep(self.clipboard_settle)
            self._keyboard.paste()
            if self.paste_settle > 0:
                time.sleep(self.paste_settle)
        self._injected = text

    def _restore_clipboard(self) -> None:
        saved = self._saved_clipboard
        self._saved_clipboard = None
        if saved is None:
            return
        try:
            self.clipboard.set_text(saved)
        except Exception as exc:  # noqa: BLE001
            log.debug("No se pudo restaurar el portapapeles: %s", exc)

    def _end_session(self, *, cancel: bool) -> None:
        if self._active and cancel and self._injected and self._keyboard is not None:
            try:
                self._keyboard.backspaces(len(self._injected))
            except Exception as exc:  # noqa: BLE001
                log.debug("No se pudo borrar el texto cancelado: %s", exc)
        if self._active:
            self._restore_clipboard()
        self._active = False
        self._injected = ""
        self._emit_state(error=None, active=False)

    def _emit_state(self, *, error: str | None, active: bool) -> None:
        if not self.on_state:
            return
        try:
            self.on_state({"active": active, "error": error, "ready": self.ready, "backend": self.backend_description()})
        except Exception:  # noqa: BLE001
            pass
