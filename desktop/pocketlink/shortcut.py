"""Atajo global de teclado en GNOME (GSetting de teclas personalizadas)."""

from __future__ import annotations

import logging
import re
import shutil
import subprocess

log = logging.getLogger("pocketlink.shortcut")

_MEDIA_KEYS = "org.gnome.settings-daemon.plugins.media-keys"
_KEYBINDINGS_KEY = "custom-keybindings"
_CUSTOM_SCHEMA = "org.gnome.settings-daemon.plugins.media-keys.custom-keybinding"
_ENTRY_PATH = "/org/gnome/settings-daemon/plugins/media-keys/custom-keybindings/pocketlink-dictate/"
_ENTRY_SCHEMA = f"{_CUSTOM_SCHEMA}:{_ENTRY_PATH}"


def _have_gsettings() -> bool:
    return bool(shutil.which("gsettings"))


def _run(args: list[str], timeout: float = 3.0) -> subprocess.CompletedProcess[str] | None:
    try:
        return subprocess.run(args, capture_output=True, text=True, timeout=timeout, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return None


def _get(schema: str, key: str) -> str | None:
    proc = _run(["gsettings", "get", schema, key])
    if not proc or proc.returncode != 0:
        return None
    return proc.stdout.strip()


def _unquote(raw: str | None) -> str | None:
    if raw is None:
        return None
    if len(raw) >= 2 and raw[0] == raw[-1] and raw[0] in ("'", '"'):
        return raw[1:-1].replace("\\'", "'").replace('\\"', '"')
    return raw


def _set_string(schema: str, key: str, value: str) -> bool:
    quoted = "'" + value.replace("'", "\\'") + "'"
    proc = _run(["gsettings", "set", schema, key, quoted])
    return bool(proc and proc.returncode == 0)


def _parse_strv(raw: str | None) -> list[str]:
    if not raw:
        return []
    matches = re.findall(r"'((?:[^'\\]|\\.)*)'|\"((?:[^\"\\]|\\.)*)\"", raw)
    return [(a or b).replace("\\'", "'").replace('\\"', '"') for a, b in matches]


def _format_strv(items: list[str]) -> str:
    # Formato GVariant aceptado por gsettings: ['/ruta/1/', '/ruta/2/']
    return "[" + ", ".join("'" + item.replace("'", "\\'") + "'" for item in items) + "]"


def supported() -> bool:
    if not _have_gsettings():
        return False
    proc = _run(["gsettings", "list-schemas"])
    return bool(proc and _MEDIA_KEYS in proc.stdout.split())


def format_binding(binding: str) -> str:
    """'<Control><Alt>m' -> 'Ctrl + Alt + M' para mostrar en la interfaz."""
    text = binding.replace("<Primary>", "<Control>")
    parts = re.findall(r"<([^>]+)>|([^<]+)", text)
    names = []
    for mod, key in parts:
        if mod:
            names.append({"Control": "Ctrl", "Alt": "Alt", "Shift": "Shift", "Super": "Super"}.get(mod, mod))
        elif key:
            names.append(key.upper() if len(key) == 1 else key.capitalize())
    return " + ".join(names)


def get_status(binding: str, command: str) -> dict:
    ok = supported()
    status = {
        "supported": ok,
        "installed": False,
        "binding": binding,
        "binding_label": format_binding(binding),
        "command": command,
        "error": None,
    }
    if not ok:
        return status
    bindings = _parse_strv(_get(_MEDIA_KEYS, _KEYBINDINGS_KEY))
    if _ENTRY_PATH not in bindings:
        return status
    cur_binding = _unquote(_get(_ENTRY_SCHEMA, "binding"))
    cur_command = _unquote(_get(_ENTRY_SCHEMA, "command"))
    status["installed"] = cur_binding == binding and cur_command == command
    if cur_binding:
        status["current_binding"] = cur_binding
    return status


def install(binding: str, command: str, name: str = "PocketLink: dictar") -> dict:
    if not supported():
        return {"ok": False, "error": "Los atajos automáticos solo están implementados para GNOME"}
    bindings = _parse_strv(_get(_MEDIA_KEYS, _KEYBINDINGS_KEY))
    if _ENTRY_PATH not in bindings:
        bindings.append(_ENTRY_PATH)
        proc = _run(["gsettings", "set", _MEDIA_KEYS, _KEYBINDINGS_KEY, _format_strv(bindings)])
        if not proc or proc.returncode != 0:
            return {"ok": False, "error": "No se pudo actualizar la lista de atajos de GNOME"}
    values = {"name": name, "command": command, "binding": binding}
    for key, value in values.items():
        if _unquote(_get(_ENTRY_SCHEMA, key)) != value:
            if not _set_string(_ENTRY_SCHEMA, key, value):
                return {"ok": False, "error": f"No se pudo configurar el atajo ({key})"}
    log.info("Atajo de GNOME instalado: %s -> %s", binding, command)
    return {"ok": True, "status": get_status(binding, command)}


def uninstall(binding: str | None = None, command: str | None = None) -> dict:
    if not supported():
        return {"ok": False, "error": "GNOME no está disponible"}
    bindings = _parse_strv(_get(_MEDIA_KEYS, _KEYBINDINGS_KEY))
    if _ENTRY_PATH in bindings:
        bindings = [b for b in bindings if b != _ENTRY_PATH]
        proc = _run(["gsettings", "set", _MEDIA_KEYS, _KEYBINDINGS_KEY, _format_strv(bindings)])
        if not proc or proc.returncode != 0:
            return {"ok": False, "error": "No se pudo actualizar la lista de atajos de GNOME"}
    for key in ("name", "command", "binding"):
        _set_string(_ENTRY_SCHEMA, key, "")
    return {"ok": True}
