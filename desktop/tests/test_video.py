import unittest

from pocketlink.video import OUT_H, OUT_W, find_loopback_device, rotation_filter


class VideoFilterTests(unittest.TestCase):
    def test_rotation_filters(self):
        f0 = rotation_filter(0)
        self.assertNotIn("transpose", f0)
        self.assertIn(f"scale={OUT_W}:{OUT_H}", f0)
        self.assertIn(f"pad={OUT_W}:{OUT_H}", f0)
        self.assertIn("format=yuv420p", f0)

        self.assertTrue(rotation_filter(90).startswith("transpose=1,"))
        self.assertTrue(rotation_filter(270).startswith("transpose=2,"))
        self.assertTrue(rotation_filter(180).startswith("transpose=1,transpose=1,"))
        # Cualquier rotación fuera de 90 grados se normaliza.
        self.assertEqual(rotation_filter(-90), rotation_filter(270))
        self.assertEqual(rotation_filter(450), rotation_filter(90))

    def test_loopback_detection_handles_missing_device(self):
        self.assertIsNone(find_loopback_device("/dev/definitely-not-a-video-device-xyz"))


if __name__ == "__main__":
    unittest.main()
