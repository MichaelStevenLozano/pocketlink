"""Descubrimiento automático: beacon UDP en Wi-Fi y puente ADB para USB."""

from __future__ import annotations

import asyncio
import contextlib
import ipaddress
import json
import logging
import os
import re
import shlex
import shutil
import socket
import subprocess
import time
from pathlib import Path

from .config import ANDROID_PACKAGE, Config, PROTOCOL_VERSION

log = logging.getLogger("pocketlink.discovery")


def find_adb() -> str | None:
    candidates = [
        os.environ.get("POCKETLINK_ADB"),
        shutil.which("adb"),
        str(Path.home() / ".local" / "bin" / "adb"),
        str(Path.home() / "Android" / "Sdk" / "platform-tools" / "adb"),
        "/usr/bin/adb",
    ]
    for candidate in candidates:
        if candidate and Path(candidate).is_file() and os.access(candidate, os.X_OK):
            return candidate
    return None


def lan_broadcast_targets() -> list[str]:
    targets = {"255.255.255.255"}
    try:
        proc = subprocess.run(
            ["ip", "-4", "-o", "addr", "show", "scope", "global"],
            capture_output=True,
            text=True,
            timeout=2,
            check=False,
        )
        for match in re.finditer(r"inet\s+(\d+\.\d+\.\d+\.\d+)/(\d+)", proc.stdout):
            try:
                iface = ipaddress.ip_interface(f"{match.group(1)}/{match.group(2)}")
                targets.add(str(iface.network.broadcast_address))
            except ValueError:
                continue
    except (OSError, subprocess.TimeoutExpired):
        pass
    return sorted(targets)


class DiscoveryBeacon:
    """Emite un beacon UDP mientras no hay teléfono conectado."""

    def __init__(self, port: int, payload_provider) -> None:
        self.port = port
        self.payload_provider = payload_provider
        self._targets = lan_broadcast_targets()
        self.wake = asyncio.Event()
        self._task: asyncio.Task | None = None
        self._stop = False
        self._active_fn = lambda: True
        self.sent = 0

    async def start(self, active_fn) -> None:
        self._active_fn = active_fn
        self._stop = False
        self.wake.set()
        self._task = asyncio.create_task(self._run(), name="pocketlink-beacon")

    async def stop(self) -> None:
        self._stop = True
        self.wake.set()
        if self._task:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._task
            self._task = None

    def trigger(self) -> None:
        """Hace que el beacon se reenvíe cuanto antes (p. ej. al desconectar el teléfono)."""
        self._targets = lan_broadcast_targets()
        self.wake.set()

    async def _run(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.setblocking(False)
        except OSError:
            pass
        try:
            while not self._stop:
                if self._active_fn():
                    payload = json.dumps(self.payload_provider(), separators=(",", ":")).encode("utf-8")
                    for target in self._targets:
                        try:
                            sock.sendto(payload, (target, self.port))
                        except OSError:
                            pass
                    self.sent += 1
                self.wake.clear()
                with contextlib.suppress(asyncio.TimeoutError):
                    await asyncio.wait_for(self.wake.wait(), timeout=2.0)
        finally:
            sock.close()


class AdbBridge:
    """Mantiene `adb reverse` y envía la configuración de emparejamiento al teléfono.

    Escucha `adb track-devices` en lugar de hacer polling: consumo de CPU casi nulo.
    """

    def __init__(self, config: Config, enabled: bool = True) -> None:
        self.config = config
        self.enabled = enabled and os.environ.get("POCKETLINK_NO_ADB", "") != "1"
        self.adb = find_adb() if self.enabled else None
        self._task: asyncio.Task | None = None
        self._stop = False
        self._prepared: set[str] = set()
        self._proc: asyncio.subprocess.Process | None = None
        self.devices: list[str] = []

    async def start(self) -> None:
        if not self.enabled or not self.adb:
            if self.enabled:
                log.info("adb no encontrado; USB usará el emparejamiento normal por código")
            return
        self._stop = False
        self._task = asyncio.create_task(self._run(), name="pocketlink-adb")

    async def stop(self) -> None:
        self._stop = True
        if self._proc and self._proc.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                self._proc.terminate()
        if self._task:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._task
            self._task = None

    async def _run(self) -> None:
        assert self.adb
        while not self._stop:
            try:
                proc = await asyncio.create_subprocess_exec(
                    self.adb,
                    "track-devices",
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                self._proc = proc
                while not self._stop and proc.stdout is not None:
                    try:
                        header = await proc.stdout.readexactly(4)
                    except asyncio.IncompleteReadError:
                        break
                    try:
                        length = int(header.decode("ascii"), 16)
                    except ValueError:
                        break
                    payload = (await proc.stdout.readexactly(length)).decode("utf-8", errors="replace")
                    await self._handle_payload(payload)
                    if proc.returncode is not None:
                        break
                if self._proc and self._proc.returncode is None:
                    with contextlib.suppress(ProcessLookupError):
                        self._proc.terminate()
                with contextlib.suppress(Exception):
                    await proc.wait()
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                log.debug("adb track-devices se detuvo: %s", exc)
            self._proc = None
            if not self._stop:
                await asyncio.sleep(4.0)

    async def _handle_payload(self, payload: str) -> None:
        current: dict[str, str] = {}
        for line in payload.replace("\r", "").split("\n"):
            parts = line.split("\t")
            if len(parts) >= 2:
                current[parts[0].strip()] = parts[1].strip()
        self.devices = [s for s, st in current.items() if st == "device"]
        for serial in list(self._prepared):
            if current.get(serial) != "device":
                self._prepared.discard(serial)
        for serial in self.devices:
            if serial not in self._prepared:
                self._prepared.add(serial)
                asyncio.create_task(self._prepare_device(serial), name=f"pocketlink-adb-{serial}")

    async def _prepare_device(self, serial: str) -> None:
        assert self.adb
        try:
            rc, out = await self._adb(serial, ["reverse", f"tcp:{self.config.port}", f"tcp:{self.config.port}"], 6)
            if rc != 0:
                log.debug("adb reverse falló para %s: %s", serial, out.strip())
                self._prepared.discard(serial)
                return
            extras = [
                "-f",
                "0x01000000",  # FLAG_RECEIVER_INCLUDE_STOPPED_PACKAGES
                "-a",
                f"{ANDROID_PACKAGE}.PAIR",
                "-n",
                f"{ANDROID_PACKAGE}/.PairingReceiver",
                "-p",
                ANDROID_PACKAGE,
                "--es",
                "host",
                "127.0.0.1",
                "--ei",
                "port",
                str(self.config.port),
                "--es",
                "token",
                self.config.auth_token,
                "--es",
                "pc_id",
                self.config.pc_id,
                "--es",
                "pc_name",
                self.config.pc_name,
            ]
            remote = "am broadcast " + " ".join(shlex.quote(str(e)) for e in extras)
            rc, out = await self._adb(serial, ["shell", remote], 8)
            ok = rc == 0 and "Broadcast completed" in out
            log.info(
                "Puente USB %s: reverse listo, configuración %s",
                serial,
                "enviada al teléfono" if ok else f"no entregada ({out.strip()[:120]})",
            )
        except Exception as exc:  # noqa: BLE001
            log.debug("No se pudo preparar %s por adb: %s", serial, exc)
            self._prepared.discard(serial)

    async def _adb(self, serial: str, args: list[str], timeout: float) -> tuple[int, str]:
        assert self.adb
        proc = await asyncio.create_subprocess_exec(
            self.adb,
            "-s",
            serial,
            *args,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.STDOUT,
        )
        try:
            out, _ = await asyncio.wait_for(proc.communicate(), timeout=timeout)
        except asyncio.TimeoutError:
            with contextlib.suppress(ProcessLookupError):
                proc.kill()
            await proc.wait()
            return 124, "timeout"
        return proc.returncode or 0, out.decode("utf-8", errors="replace")
