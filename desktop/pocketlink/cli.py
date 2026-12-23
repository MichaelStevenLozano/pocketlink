"""Interfaz de línea de órdenes de PocketLink (PC)."""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

from . import __version__, config as config_mod, shortcut
from .config import load_config_readonly


class ControlError(RuntimeError):
    def __init__(self, message: str, code: int = 1) -> None:
        super().__init__(message)
        self.code = code


def control_request(action: str, *, timeout: float = 6.0, **extra) -> dict:
    cfg = load_config_readonly()
    url = f"http://127.0.0.1:{cfg.control_port}/control"
    body = {"action": action, **extra}
    req = urllib.request.Request(
        url,
        data=json.dumps(body).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            payload = json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        try:
            payload = json.loads(exc.read().decode("utf-8"))
        except Exception:  # noqa: BLE001
            raise ControlError(f"El daemon respondió con error HTTP {exc.code}") from exc
        # 409 trae un mensaje útil (p. ej. no hay teléfono conectado).
        raise ControlError(str(payload.get("error") or f"Error HTTP {exc.code}"), code=2) from exc
    except urllib.error.URLError as exc:
        raise ControlError(
            "PocketLink no está abierto en este equipo. Abre la app de escritorio PocketLink y vuelve a intentarlo.",
            code=1,
        ) from exc
    except (TimeoutError, OSError) as exc:
        raise ControlError(f"No se pudo contactar con PocketLink: {exc}") from exc
    if not payload.get("ok"):
        raise ControlError(str(payload.get("error") or "Comando rechazado"), code=2)
    return payload


def get_status(timeout: float = 3.0) -> dict:
    cfg = load_config_readonly()
    url = f"http://127.0.0.1:{cfg.control_port}/status"
    try:
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except Exception as exc:  # noqa: BLE001
        raise ControlError(
            "PocketLink no está abierto en este equipo. Abre la app de escritorio PocketLink.",
            code=1,
        ) from exc


def _notify_error(message: str) -> None:
    """Muestra la error en una notificación de escritorio cuando se lanza desde el atajo."""
    if not os.environ.get("DBUS_SESSION_BUS_ADDRESS") or not shutil.which("notify-send"):
        return
    try:
        subprocess.run(
            ["notify-send", "-a", "PocketLink", "-u", "normal", "-t", "3500", "PocketLink", message],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=2,
            check=False,
        )
    except Exception:  # noqa: BLE001
        pass


def _print_state_summary(state: dict) -> None:
    conn = state.get("connection", {})
    modes = state.get("modes", {})
    sinks = state.get("sinks", {})
    if conn.get("connected"):
        transport = {"usb": "USB", "wifi": "Wi-Fi"}.get(conn.get("transport"), conn.get("transport") or "?")
        print(f"Teléfono: {conn.get('device')} (Android {conn.get('android') or '?'}) · {transport} · {conn.get('ip')}")
    else:
        print("Teléfono: sin conexión")
    print(
        "Modos: "
        f"micrófono={'encendido' if modes.get('mic') else 'apagado'}, "
        f"cámara={'encendida' if modes.get('camera') else 'apagada'}, "
        f"dictado={modes.get('dictation_phase', 'idle')}"
    )
    audio = sinks.get("audio", {})
    video = sinks.get("video", {})
    inp = sinks.get("input", {})
    sc = sinks.get("shortcut", {})
    print(f"Audio virtual: {'listo (' + str(audio.get('source')) + ')' if audio.get('ready') else 'NO · ' + str(audio.get('error'))}")
    print(f"Cámara virtual: {'listo (' + str(video.get('device') or video.get('description')) + ')' if video.get('ready') else 'NO · ' + str(video.get('error'))}")
    print(f"Inserción de texto: {'lista (' + str(inp.get('backend')) + ')' if inp.get('ready') else 'NO · ' + str(inp.get('error'))}")
    print(f"Atajo: {'instalado ' + str(sc.get('binding_label')) if sc.get('installed') else 'no instalado'}")
    if state.get("last_error"):
        print(f"Último aviso: {state['last_error']}")


def cmd_dictate(args: argparse.Namespace) -> int:
    action = {"toggle": "dictate_toggle", "start": "dictate_start", "stop": "dictate_stop"}[args.action]
    try:
        payload = control_request(action)
    except ControlError as exc:
        # Si el atajo se pulsa sin teléfono, el aviso también sale como notificación.
        if exc.code == 2 or "no está abierto" in str(exc):
            _notify_error(str(exc))
        print(f"PocketLink: {exc}", file=sys.stderr)
        return exc.code
    phase = payload["state"]["modes"]["dictation_phase"]
    if args.action == "stop" or (args.action == "toggle" and phase not in ("starting", "listening")):
        print("Dictado detenido")
    else:
        print("Dictado activado")
    return 0


def cmd_status(args: argparse.Namespace) -> int:
    try:
        state = get_status()
    except ControlError as exc:
        print(f"PocketLink: {exc}", file=sys.stderr)
        return exc.code
    if args.json:
        print(json.dumps(state, indent=2, ensure_ascii=False))
    else:
        _print_state_summary(state)
    return 0


def cmd_control(args: argparse.Namespace) -> int:
    extra = {}
    for item in args.params:
        if "=" in item:
            key, val = item.split("=", 1)
            extra[key] = val if not val.lower() in ("true", "false", "on", "off", "1", "0") else val.lower() in ("true", "on", "1")
    try:
        payload = control_request(args.action, **extra)
    except ControlError as exc:
        print(f"PocketLink: {exc}", file=sys.stderr)
        return exc.code
    if args.json:
        print(json.dumps(payload["state"], indent=2, ensure_ascii=False))
    else:
        _print_state_summary(payload["state"])
    return 0


def cmd_pair_code(args: argparse.Namespace) -> int:
    try:
        state = get_status()
    except ControlError as exc:
        print(f"PocketLink: {exc}", file=sys.stderr)
        return exc.code
    print(state.get("pairing_code_pretty") or state.get("pairing_code"))
    print("Introdúcelo en el teléfono cuando pida el código de vinculación por Wi-Fi.", file=sys.stderr)
    return 0


def cmd_setup_shortcut(args: argparse.Namespace) -> int:
    cfg = load_config_readonly()
    command = args.command or cfg.shortcut_command
    result = shortcut.install(cfg.shortcut_binding, command)
    if not result.get("ok"):
        print(f"No se pudo instalar el atajo: {result.get('error')}", file=sys.stderr)
        return 1
    print(f"Atajo instalado: {shortcut.format_binding(cfg.shortcut_binding)} → {command}")
    return 0


def cmd_remove_shortcut(args: argparse.Namespace) -> int:
    shortcut.uninstall()
    print("Atajo de PocketLink eliminado")
    return 0


def _check(label: str, ok: bool, detail: str = "") -> None:
    mark = "✓" if ok else "✗"
    line = f"  {mark} {label}"
    if detail:
        line += f" — {detail}"
    print(line)


def cmd_doctor(args: argparse.Namespace) -> int:
    from .inject import Clipboard, uinput_available
    from .video import find_loopback_device

    print(f"PocketLink {__version__} · diagnóstico\n")
    print("Configuración")
    cfg_path = config_mod.config_dir() / "config.json"
    _check("config.json", cfg_path.exists(), str(cfg_path))
    print("\nRed y conexión")
    adb = shutil.which("adb") or str(Path.home() / ".local/bin/adb")
    _check("adb", bool(shutil.which("adb") or Path(adb).is_file()), adb)
    _check("Puerto WebSocket", True, f"0.0.0.0:{load_config_readonly().port}")
    print("\nMicrófono virtual (PipeWire/PulseAudio)")
    try:
        import ctypes.util

        lib = ctypes.util.find_library("pulse")
        _check("libpulse", bool(lib), lib or "no encontrada")
    except Exception:  # noqa: BLE001
        _check("libpulse", False)
    pipewire = shutil.which("pipewire")
    _check("PipeWire", bool(pipewire), pipewire or "no está en PATH")
    print("\nCámara virtual (v4l2loopback)")
    dev = find_loopback_device(load_config_readonly().video_device)
    _check("Dispositivo /dev/video*", bool(dev), dev or "no se encontró ninguno con etiqueta de loopback")
    mod_present = Path("/sys/module/v4l2loopback").exists() or Path("/lib/modules").exists()
    _check("Módulo v4l2loopback cargado", Path("/sys/module/v4l2loopback").exists(),
           "si falta: ejecuta scripts/setup-system.sh (pide sudo)")
    print("\nInserción de texto (dictado)")
    uinput_ok = uinput_available()
    _check("/dev/uinput accesible", uinput_ok, "el usuario de la sesión necesita permiso de escritura")
    clip = Clipboard()
    _check("Portapapeles", clip.available, clip.tool or "instala xclip (X11/XWayland) o wl-clipboard (Wayland)")
    print("\nAtajo global")
    st = shortcut.get_status(load_config_readonly().shortcut_binding, load_config_readonly().shortcut_command)
    _check("Atajo de GNOME", bool(st.get("installed")), st.get("binding_label") if st.get("installed") else "puedes instalarlo desde la app")
    print("\nServicio en ejecución")
    try:
        state = get_status()
        _check("Daemon", True, f"teléfono {'conectado' if state['connection']['connected'] else 'desconectado'}")
    except ControlError as exc:
        _check("Daemon", False, str(exc))
    return 0


def cmd_daemon(args: argparse.Namespace) -> int:
    from .backend import BackendError, PocketLinkBackend
    from .config import load_config

    cfg = load_config()
    last_line = ""

    def notify():
        nonlocal last_line
        try:
            st = backend.snapshot()
            conn = st["connection"]
            modes = st["modes"]
            line = (
                f"conectado={conn['connected']} transporte={conn['transport']} "
                f"mic={modes['mic']} camara={modes['camera']} dictado={modes['dictation_phase']}"
            )
            if line != last_line:
                last_line = line
                print(f"[pocketlink] {line}", flush=True)
        except Exception:  # noqa: BLE001
            pass

    backend = PocketLinkBackend(cfg, notifier=notify)
    try:
        backend.start_thread()
    except BackendError as exc:
        print(f"No se pudo iniciar PocketLink: {exc}", file=sys.stderr)
        return 1
    print(f"PocketLink escuchando: código Wi-Fi {cfg.pairing_code_pretty()}", flush=True)
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        pass
    finally:
        backend.stop_thread()
    return 0


def cmd_gui(args: argparse.Namespace) -> int:
    from .gui import run_gui

    return run_gui()


def cmd_version(args: argparse.Namespace) -> int:
    print(f"PocketLink {__version__}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="pocketlink",
        description="PocketLink: usa tu teléfono Android como micrófono, cámara y dictado en tu PC Linux.",
    )
    parser.add_argument("--version", action="version", version=f"PocketLink {__version__}")
    sub = parser.add_subparsers(dest="command")

    p = sub.add_parser("gui", help="abre la aplicación de escritorio (por defecto)")
    p.set_defaults(func=cmd_gui)

    p = sub.add_parser("daemon", help="ejecuta el backend sin interfaz")
    p.set_defaults(func=cmd_daemon)

    p = sub.add_parser("dictate", help="activa o desactiva el dictado remoto")
    p.add_argument("action", nargs="?", default="toggle", choices=["toggle", "start", "stop"])
    p.set_defaults(func=cmd_dictate)

    p = sub.add_parser("status", help="muestra el estado de PocketLink")
    p.add_argument("--json", action="store_true", help="salida JSON completa")
    p.set_defaults(func=cmd_status)

    p = sub.add_parser("control", help="envía una acción al daemon (mic_on, camera_on, refresh, …)")
    p.add_argument("action")
    p.add_argument("params", nargs="*", help="pares clave=valor para set_mode")
    p.add_argument("--json", action="store_true")
    p.set_defaults(func=cmd_control)

    p = sub.add_parser("pair-code", help="muestra el código de vinculación Wi-Fi actual")
    p.set_defaults(func=cmd_pair_code)

    p = sub.add_parser("setup-shortcut", help="instala el atajo global en GNOME")
    p.add_argument("--command", default=None, help="comando a ejecutar (por defecto: pocketlink dictate toggle)")
    p.set_defaults(func=cmd_setup_shortcut)

    p = sub.add_parser("remove-shortcut", help="quita el atajo global de GNOME")
    p.set_defaults(func=cmd_remove_shortcut)

    p = sub.add_parser("doctor", help="comprueba los requisitos del sistema")
    p.set_defaults(func=cmd_doctor)

    p = sub.add_parser("version", help="muestra la versión")
    p.set_defaults(func=cmd_version)
    return parser


def _setup_logging(command: str) -> None:
    import logging
    from logging.handlers import RotatingFileHandler

    fmt = logging.Formatter("%(asctime)s %(levelname)s %(name)s: %(message)s")
    logger = logging.getLogger()
    logger.setLevel(logging.INFO)
    logger.handlers.clear()
    try:
        log_dir = config_mod.cache_dir()
        log_dir.mkdir(parents=True, exist_ok=True)
        file_handler = RotatingFileHandler(
            log_dir / "pocketlink.log", maxBytes=1_000_000, backupCount=1, encoding="utf-8"
        )
        file_handler.setFormatter(fmt)
        logger.addHandler(file_handler)
    except OSError:
        pass
    if command == "daemon" or os.environ.get("POCKETLINK_LOG_STDERR") == "1":
        stream = logging.StreamHandler()
        stream.setFormatter(fmt)
        logger.addHandler(stream)
    if not logger.handlers:
        logger.addHandler(logging.NullHandler())


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if not getattr(args, "command", None):
        args.command = "gui"
        args.func = cmd_gui
    _setup_logging(args.command)
    try:
        return int(args.func(args) or 0)
    except KeyboardInterrupt:
        return 130
