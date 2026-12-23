"""Configuración persistente de PocketLink (PC)."""

from __future__ import annotations

import json
import os
import secrets
import socket
import uuid
from dataclasses import asdict, dataclass, field
from pathlib import Path

APP_ID = "pocketlink"
ANDROID_PACKAGE = "com.michaellozano.pocketlink"
DEFAULT_PORT = 47800
DEFAULT_DISCOVERY_PORT = 47801
DEFAULT_CONTROL_PORT = 47802
DEFAULT_BINDING = "<Control><Alt>m"
PROTOCOL_VERSION = 1


def _home() -> Path:
    return Path.home()


def config_dir() -> Path:
    base = os.environ.get("POCKETLINK_CONFIG_DIR")
    if base:
        return Path(base).expanduser()
    xdg = os.environ.get("XDG_CONFIG_HOME")
    return (Path(xdg).expanduser() if xdg else _home() / ".config") / APP_ID


def data_dir() -> Path:
    base = os.environ.get("POCKETLINK_DATA_DIR")
    if base:
        return Path(base).expanduser()
    xdg = os.environ.get("XDG_DATA_HOME")
    return (Path(xdg).expanduser() if xdg else _home() / ".local" / "share") / APP_ID


def cache_dir() -> Path:
    xdg = os.environ.get("XDG_CACHE_HOME")
    return (Path(xdg).expanduser() if xdg else _home() / ".cache") / APP_ID


def runtime_dir() -> Path:
    base = os.environ.get("POCKETLINK_RUNTIME_DIR")
    if base:
        return Path(base).expanduser()
    xdg = os.environ.get("XDG_RUNTIME_DIR")
    uid = os.getuid()
    return (Path(xdg) if xdg else Path("/tmp")) / (APP_ID if xdg else f"{APP_ID}-{uid}")


def default_pc_name() -> str:
    name = socket.gethostname().split(".")[0].strip()
    return name or "Mi PC"


def new_pair_code() -> str:
    return f"{secrets.randbelow(1_000_000):06d}"


@dataclass
class Config:
    pc_id: str = field(default_factory=lambda: uuid.uuid4().hex)
    pc_name: str = field(default_factory=default_pc_name)
    auth_token: str = field(default_factory=lambda: secrets.token_urlsafe(32))
    pair_code: str = field(default_factory=new_pair_code)
    port: int = DEFAULT_PORT
    discovery_port: int = DEFAULT_DISCOVERY_PORT
    control_port: int = DEFAULT_CONTROL_PORT
    shortcut_enabled: bool = True
    shortcut_binding: str = DEFAULT_BINDING
    shortcut_command: str = "pocketlink dictate toggle"
    video_device: str | None = None
    paste_shortcut: str = "ctrl+v"
    audio_rate: int = 48000

    @property
    def config_path(self) -> Path:
        return config_dir() / "config.json"

    def save(self) -> None:
        path = self.config_path
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(asdict(self), indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        os.chmod(tmp, 0o600)
        tmp.replace(path)

    def rotate_pair_code(self) -> str:
        self.pair_code = new_pair_code()
        self.save()
        return self.pair_code

    def pairing_code_pretty(self) -> str:
        return f"{self.pair_code[:3]} {self.pair_code[3:]}"


def load_config_readonly(*, env_overrides: bool = True) -> Config:
    """Lee la configuración sin rotar el código ni escribir en disco (para la CLI)."""
    path = config_dir() / "config.json"
    data: dict = {}
    if path.exists():
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            data = {}
    known = {f for f in Config.__dataclass_fields__}  # type: ignore[attr-defined]
    cfg = Config(**{k: v for k, v in data.items() if k in known})
    if env_overrides:
        for env_name, attr, cast in (
            ("POCKETLINK_PORT", "port", int),
            ("POCKETLINK_DISCOVERY_PORT", "discovery_port", int),
            ("POCKETLINK_CONTROL_PORT", "control_port", int),
        ):
            raw = os.environ.get(env_name)
            if raw:
                try:
                    setattr(cfg, attr, cast(raw))
                except ValueError:
                    pass
    return cfg


def load_config(*, env_overrides: bool = True) -> Config:
    """Carga config.json o crea una configuración nueva con tokens seguros."""
    path = config_dir() / "config.json"
    data: dict = {}
    if path.exists():
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            data = {}
    known = {f for f in Config.__dataclass_fields__}  # type: ignore[attr-defined]
    cfg = Config(**{k: v for k, v in data.items() if k in known})
    # Un código de vinculación nuevo en cada arranque reduce la ventana de exposición.
    cfg.pair_code = new_pair_code()
    if env_overrides:
        for env_name, attr, cast in (
            ("POCKETLINK_PORT", "port", int),
            ("POCKETLINK_DISCOVERY_PORT", "discovery_port", int),
            ("POCKETLINK_CONTROL_PORT", "control_port", int),
        ):
            raw = os.environ.get(env_name)
            if raw:
                try:
                    setattr(cfg, attr, cast(raw))
                except ValueError:
                    pass
    cfg.save()
    return cfg
