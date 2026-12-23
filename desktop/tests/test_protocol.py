import struct
import unittest

from pocketlink.protocol import (
    FLAG_KEYFRAME,
    MAX_VIDEO_PAYLOAD,
    ProtocolError,
    decode_json,
    encode_json,
    pack_audio,
    pack_video,
    unpack_audio,
    unpack_video,
)


class ProtocolTests(unittest.TestCase):
    def test_audio_roundtrip(self):
        pcm = struct.pack("<4h", 1, -2, 3, -4)
        packet = pack_audio(0x01020304, pcm)
        self.assertEqual(packet[0], 1)
        self.assertEqual(len(packet), 5 + len(pcm))
        seq, out = unpack_audio(packet)
        self.assertEqual(seq, 0x01020304)
        self.assertEqual(out, pcm)

    def test_audio_rejects_bad_input(self):
        with self.assertRaises(ProtocolError):
            pack_audio(0, b"\x00")
        with self.assertRaises(ProtocolError):
            unpack_audio(b"\x01\x00\x00")
        with self.assertRaises(ProtocolError):
            unpack_audio(pack_audio(0, b"\x00\x00\x00"))  # tipo incorrecto
        with self.assertRaises(ProtocolError):
            unpack_audio(b"\x01" + b"\x00" * 4 + b"\x01")  # PCM impar

    def test_video_roundtrip(self):
        payload = b"\x00\x00\x00\x01\x67" + bytes(range(64))
        packet = pack_video(FLAG_KEYFRAME, 123456, payload)
        self.assertEqual(len(packet), 10 + len(payload))
        flags, pts, out = unpack_video(packet)
        self.assertEqual(flags, FLAG_KEYFRAME)
        self.assertEqual(pts, 123456)
        self.assertEqual(out, payload)

    def test_video_rejects_truncated_and_oversized(self):
        packet = pack_video(0, 0, b"abc")
        with self.assertRaises(ProtocolError):
            unpack_video(packet[:-1])
        with self.assertRaises(ProtocolError):
            pack_video(0, 0, b"x" * (MAX_VIDEO_PAYLOAD + 1))

    def test_json_helpers(self):
        obj = {"type": "hola", "texto": "ñandú"}
        self.assertEqual(decode_json(encode_json(obj)), obj)
        self.assertIsNone(decode_json("no es json"))
        self.assertIsNone(decode_json("[1,2,3]"))
        self.assertIsNone(decode_json("42"))


if __name__ == "__main__":
    unittest.main()
