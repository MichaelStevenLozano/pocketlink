import threading
import time
import unittest
from unittest import mock

from pocketlink.inject import Clipboard, DictationInjector, InjectionError


class FakeClipboard:
    def __init__(self, initial="previo", available=True):
        self.text = initial
        self.available = available
        self.tool = "fake-clipboard"
        self.set_calls = []

    def set_text(self, text):
        if not self.available:
            raise InjectionError("portapapeles no disponible")
        self.text = text
        self.set_calls.append(text)

    def get_text(self, timeout=1.0):
        return self.text if self.available else None


class FakeKeyboard:
    def __init__(self):
        self.calls = []
        self.opened = False
        self.closed = False

    def open(self):
        self.opened = True
        self.calls.append(("open",))

    def paste(self):
        self.calls.append(("paste",))

    def backspaces(self, count):
        self.calls.append(("backspaces", count))

    def close(self):
        self.closed = True
        self.calls.append(("close",))


def make_injector(clipboard=None, keyboard=None, events=None, **kwargs):
    clipboard = clipboard or FakeClipboard()
    keyboard = keyboard or FakeKeyboard()
    events = events if events is not None else []
    kwargs.setdefault("clipboard_settle", 0.0)
    kwargs.setdefault("paste_settle", 0.0)
    injector = DictationInjector(
        on_state=events.append,
        clipboard=clipboard,
        keyboard_factory=lambda: keyboard,
        **kwargs,
    )
    return injector, clipboard, keyboard, events


class InjectorTests(unittest.TestCase):
    def test_streaming_diffs_paste_and_restore_clipboard(self):
        inj, clip, kb, _ = make_injector()
        inj.start()
        self.assertTrue(inj.wait_idle(2.0))
        self.assertTrue(kb.opened)
        inj.feed("Hola ")
        self.assertTrue(inj.wait_idle(2.0))
        inj.feed("Hola mundo")
        self.assertTrue(inj.wait_idle(2.0))
        inj.finish("Hola mundo.")
        self.assertTrue(inj.wait_idle(3.0))
        self.assertEqual(clip.set_calls, ["Hola ", "mundo", ".", "previo"])
        self.assertEqual(kb.calls.count(("paste",)), 3)
        self.assertFalse(any(c[0] == "backspaces" for c in kb.calls if c[0] != "open"))
        inj.stop()
        self.assertTrue(kb.closed)

    def test_corrections_send_backspaces(self):
        inj, clip, kb, _ = make_injector()
        inj.start()
        inj.feed("Hola mundo")
        self.assertTrue(inj.wait_idle(2.0))
        inj.feed("Hola mun")
        inj.finish("Hola mun")
        self.assertTrue(inj.wait_idle(3.0))
        backspaces = [c[1] for c in kb.calls if c[0] == "backspaces"]
        self.assertEqual(backspaces, [2])
        # El portapapeles se restauró al valor inicial.
        self.assertEqual(clip.text, "previo")
        inj.stop()

    def test_cancel_borrows_back_injected_text(self):
        inj, clip, kb, _ = make_injector()
        inj.start()
        inj.feed("abc")
        self.assertTrue(inj.wait_idle(2.0))
        inj.cancel()
        self.assertTrue(inj.wait_idle(3.0))
        backspaces = [c[1] for c in kb.calls if c[0] == "backspaces"]
        self.assertEqual(backspaces, [3])
        self.assertEqual(clip.text, "previo")
        inj.stop()
        self.assertTrue(kb.closed)

    def test_unavailable_clipboard_reports_error(self):
        clip = FakeClipboard(available=False)
        inj, _, kb, events = make_injector(clipboard=clip)
        inj.start()
        self.assertTrue(inj.wait_idle(2.0))
        inj.feed("hola")
        self.assertTrue(inj.wait_idle(2.0))
        self.assertTrue(any(e.get("error") for e in events if isinstance(e, dict)))
        self.assertFalse(inj.ready)
        inj.stop()
        self.assertTrue(kb.closed)

    def test_coalesces_pending_updates_to_avoid_clipboard_races(self):
        class BlockingClipboard(FakeClipboard):
            def __init__(self):
                super().__init__()
                self.first_delta = threading.Event()
                self.release = threading.Event()
                self._block_next = True

            def set_text(self, text):
                if self._block_next and text != "previo":
                    self._block_next = False
                    self.first_delta.set()
                    self.release.wait(2.0)
                super().set_text(text)

        clip = BlockingClipboard()
        inj, _, kb, _ = make_injector(clipboard=clip)
        inj.start()
        self.assertTrue(inj.wait_idle(2.0))
        inj.feed("Hola")
        self.assertTrue(clip.first_delta.wait(2.0))
        inj.feed("Hola mundo")
        inj.feed("Hola mundo cruel")
        clip.release.set()
        inj.finish("Hola mundo cruel")
        self.assertTrue(inj.wait_idle(3.0))
        self.assertEqual(kb.calls.count(("paste",)), 2)
        self.assertEqual(clip.set_calls, ["Hola", " mundo cruel", "previo"])
        self.assertEqual(clip.text, "previo")
        inj.stop()

    def test_shortcut_validation(self):
        inj, _, _, _ = make_injector(paste_shortcut="ctrl+v")
        self.assertEqual(inj.paste_shortcut, "ctrl+v")
        with self.assertRaises(InjectionError):
            make_injector(paste_shortcut="ctrl+x")
            # El error se lanza al construir el teclado real; comprobamos el parser directamente.
            from pocketlink.inject import UInputKeyboard

            UInputKeyboard._parse_shortcut("ctrl+x")
        from pocketlink.inject import UInputKeyboard

        self.assertEqual(UInputKeyboard._parse_shortcut("ctrl+shift+v"), [29, 42, 47])


if __name__ == "__main__":
    unittest.main()


class ClipboardSelectionTests(unittest.TestCase):
    def test_prefers_xclip_on_wayland_when_xwayland_is_available(self):
        env = {"DISPLAY": ":0", "WAYLAND_DISPLAY": "wayland-0"}
        available = {"xclip", "wl-copy", "wl-paste"}

        def which(name):
            return f"/usr/bin/{name}" if name in available else None

        with mock.patch.dict("os.environ", env, clear=True), mock.patch(
            "pocketlink.inject.shutil.which", side_effect=which
        ):
            clip = Clipboard()
        self.assertEqual(clip.tool, "xclip")
        self.assertEqual(clip._kind, "x11")
        self.assertTrue(clip.available)

    def test_falls_back_to_wl_clipboard_without_xclip(self):
        env = {"WAYLAND_DISPLAY": "wayland-0"}
        available = {"wl-copy", "wl-paste"}

        def which(name):
            return f"/usr/bin/{name}" if name in available else None

        with mock.patch.dict("os.environ", env, clear=True), mock.patch(
            "pocketlink.inject.shutil.which", side_effect=which
        ):
            clip = Clipboard()
        self.assertEqual(clip.tool, "wl-clipboard")
        self.assertEqual(clip._kind, "wayland")

    def test_reports_unavailable_without_any_clipboard_tool(self):
        with mock.patch.dict("os.environ", {}, clear=True), mock.patch(
            "pocketlink.inject.shutil.which", return_value=None
        ):
            clip = Clipboard()
        self.assertFalse(clip.available)
        self.assertIsNone(clip.tool)
