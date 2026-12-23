"""Protocolo binario/JSON compartido con la app Android."""

from __future__ import annotations

import json
import struct
from typing import Any

MSG_AUDIO = 1
MSG_VIDEO = 2

_AUDIO_HEADER = struct.Struct(">BI")  # tipo, secuencia
_VIDEO_HEADER = struct.Struct(">BBII")  # tipo, flags, pts_us, longitud
MAX_VIDEO_PAYLOAD = 4 * 1024 * 1024
FLAG_KEYFRAME = 0x01


class ProtocolError(ValueError):
    pass


def pack_audio(seq: int, pcm: bytes) -> bytes:
    if len(pcm) % 2:
        raise ProtocolError("el PCM debe tener un número par de bytes")
    return _AUDIO_HEADER.pack(MSG_AUDIO, seq & 0xFFFFFFFF) + pcm


def unpack_audio(data: bytes) -> tuple[int, bytes]:
    if len(data) < _AUDIO_HEADER.size:
        raise ProtocolError("paquete de audio demasiado corto")
    msg_type, seq = _AUDIO_HEADER.unpack_from(data, 0)
    if msg_type != MSG_AUDIO:
        raise ProtocolError("tipo de paquete de audio inválido")
    pcm = data[_AUDIO_HEADER.size :]
    if not pcm or len(pcm) % 2:
        raise ProtocolError("PCM vacío o desalineado")
    return seq, pcm


def pack_video(flags: int, pts_us: int, payload: bytes) -> bytes:
    if len(payload) > MAX_VIDEO_PAYLOAD:
        raise ProtocolError("fotograma H.264 demasiado grande")
    return _VIDEO_HEADER.pack(MSG_VIDEO, flags & 0xFF, int(pts_us) & 0xFFFFFFFF, len(payload)) + payload


def unpack_video(data: bytes) -> tuple[int, int, bytes]:
    if len(data) < _VIDEO_HEADER.size:
        raise ProtocolError("paquete de vídeo demasiado corto")
    msg_type, flags, pts, length = _VIDEO_HEADER.unpack_from(data, 0)
    if msg_type != MSG_VIDEO:
        raise ProtocolError("tipo de paquete de vídeo inválido")
    if length > MAX_VIDEO_PAYLOAD:
        raise ProtocolError("fotograma H.264 demasiado grande")
    start = _VIDEO_HEADER.size
    payload = data[start : start + length]
    if len(payload) != length:
        raise ProtocolError("fotograma H.264 truncado")
    return flags, pts, payload


def encode_json(obj: dict[str, Any]) -> str:
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))


def decode_json(text: str) -> dict[str, Any] | None:
    try:
        value = json.loads(text)
    except (TypeError, ValueError):
        return None
    return value if isinstance(value, dict) else None


def hello(token: str, pc_id: str, device: str, android: str, transport: str) -> dict[str, Any]:
    return {
        "type": "hello",
        "protocol": 1,
        "token": token,
        "pc_id": pc_id,
        "device": device,
        "android": android,
        "transport": transport,
    }
