"""Aplicación de escritorio de PocketLink (GTK 4 + Libadwaita)."""

from __future__ import annotations

import logging
import math
import os
import shlex
import subprocess
import threading
from pathlib import Path
from typing import Callable

import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Adw", "1")
gi.require_version("Gdk", "4.0")
gi.require_foreign("cairo")

import cairo  # noqa: E402
from gi.repository import Adw, Gdk, Gio, GLib, Gtk, Pango  # noqa: E402

from . import __version__  # noqa: E402
from .backend import BackendError, PocketLinkBackend  # noqa: E402
from .config import data_dir, load_config  # noqa: E402

log = logging.getLogger("pocketlink.gui")

ASSETS = Path(__file__).resolve().parent / "assets"
APP_ID = os.environ.get("POCKETLINK_GUI_APP_ID", "dev.michaellozano.PocketLink")

INK = "#17191F"
CREAM = "#F4F0E6"
COBALT = "#2E4BFF"
CORAL = "#FF6B45"


def _rgb(hex_color: str) -> tuple[float, float, float]:
    h = hex_color.lstrip("#")
    return tuple(int(h[i : i + 2], 16) / 255.0 for i in (0, 2, 4))  # type: ignore[return-value]


def _rounded_rect(cr: cairo.Context, x: float, y: float, w: float, h: float, r: float) -> None:
    r = min(r, w / 2, h / 2)
    cr.new_sub_path()
    cr.arc(x + w - r, y + r, r, -math.pi / 2, 0)
    cr.arc(x + w - r, y + h - r, r, 0, math.pi / 2)
    cr.arc(x + r, y + h - r, r, math.pi / 2, math.pi)
    cr.arc(x + r, y + r, r, math.pi, 3 * math.pi / 2)
    cr.close_path()


def _icon(filename: str, size: int = 24) -> Gtk.Image:
    path = ASSETS / "icons" / filename
    try:
        image = Gtk.Image.new_from_file(str(path))
        image.set_pixel_size(size)
        return image
    except Exception:  # noqa: BLE001
        return Gtk.Image.new_from_icon_name("image-missing", Gtk.IconSize.NORMAL)


class LinkCanvas(Gtk.DrawingArea):
    """Ilustración del enlace teléfono ↔ PC. Solo anima mientras busca teléfono."""

    def __init__(self) -> None:
        super().__init__()
        self.set_content_height(60)
        self.set_hexpand(True)
        self._connected = False
        self._phase = 0.0
        self._timer = 0
        self._can_animate = False
        self.set_draw_func(self._draw)
        self.connect("destroy", self._on_destroy)

    def set_connected(self, connected: bool) -> None:
        self._connected = connected
        self._sync_timer()
        self.queue_draw()

    def set_can_animate(self, can: bool) -> None:
        self._can_animate = can
        self._sync_timer()

    def _on_destroy(self, *_args) -> None:
        if self._timer:
            GLib.source_remove(self._timer)
            self._timer = 0

    def _sync_timer(self) -> None:
        should = self._can_animate and not self._connected
        if should and not self._timer:
            self._timer = GLib.timeout_add(50, self._tick)
        elif not should and self._timer:
            GLib.source_remove(self._timer)
            self._timer = 0

    def _tick(self) -> bool:
        if not self._can_animate or self._connected:
            self._timer = 0
            return False
        self._phase = (self._phase + 0.016) % 1.0
        self.queue_draw()
        return True

    @staticmethod
    def _bezier(t: float, p0, p1, p2, p3):
        u = 1.0 - t
        x = u**3 * p0[0] + 3 * u * u * t * p1[0] + 3 * u * t * t * p2[0] + t**3 * p3[0]
        y = u**3 * p0[1] + 3 * u * u * t * p1[1] + 3 * u * t * t * p2[1] + t**3 * p3[1]
        return x, y

    def _draw(self, _area, cr: cairo.Context, width: int, height: int) -> None:
        w, h = float(width), float(height)
        if w < 80:
            return
        cy = h / 2.0
        cream = _rgb(CREAM)
        cobalt = _rgb(COBALT)
        coral = _rgb(CORAL)
        ink = _rgb(INK)

        # Teléfono (nodo coral)
        px, py, pw, ph = 7.0, cy - 23.0, 30.0, 46.0
        _rounded_rect(cr, px, py, pw, ph, 9.0)
        cr.set_source_rgb(*coral)
        cr.fill_preserve()
        cr.set_source_rgba(*cream, 0.95)
        cr.set_line_width(2.0)
        cr.stroke()
        cr.set_source_rgba(*cream, 0.9)
        cr.arc(px + pw / 2, py + ph - 7.0, 1.8, 0, 2 * math.pi)
        cr.fill()

        # Portátil (nodo crema)
        lx, ly, lw, lh = w - 68.0, cy - 25.0, 54.0, 34.0
        _rounded_rect(cr, lx, ly, lw, lh, 6.0)
        cr.set_source_rgba(*cream, 0.95)
        cr.set_line_width(2.2)
        cr.stroke()
        cr.set_source_rgb(*cobalt)
        _rounded_rect(cr, lx + 7.0, ly + 7.0, lw - 14.0, lh - 14.0, 3.0)
        cr.fill()
        cr.set_source_rgba(*cream, 0.95)
        cr.set_line_width(2.4)
        cr.set_line_cap(cairo.LINE_CAP_ROUND)
        cr.move_to(lx - 7.0, cy + 15.0)
        cr.line_to(lx + lw + 9.0, cy + 15.0)
        cr.stroke()

        # Cable / enlace
        p0 = (px + pw + 4.0, cy - 2.0)
        p3 = (lx - 12.0, cy - 2.0)
        p1 = (w * 0.30, cy - 30.0)
        p2 = (w * 0.64, cy - 30.0)
        if self._connected:
            cr.set_source_rgba(*cream, 0.96)
            cr.set_line_width(2.5)
            cr.move_to(*p0)
            cr.curve_to(*p1, *p2, *p3)
            cr.stroke()
            mx, my = self._bezier(0.5, p0, p1, p2, p3)
            cr.set_source_rgb(*ink)
            cr.arc(mx, my, 6.5, 0, 2 * math.pi)
            cr.fill()
            cr.set_source_rgb(*coral)
            cr.arc(mx, my, 4.4, 0, 2 * math.pi)
            cr.fill()
        else:
            cr.save()
            cr.set_source_rgba(*cream, 0.42)
            cr.set_line_width(2.0)
            cr.set_dash([3.0, 5.5])
            cr.set_line_cap(cairo.LINE_CAP_ROUND)
            cr.move_to(*p0)
            cr.curve_to(*p1, *p2, *p3)
            cr.stroke()
            cr.restore()
            # Punto viajero
            t = self._phase
            mx, my = self._bezier(t, p0, p1, p2, p3)
            fade = math.sin(math.pi * t)
            cr.set_source_rgba(*coral, 0.25 + 0.75 * max(0.0, fade))
            cr.arc(mx, my, 4.6, 0, 2 * math.pi)
            cr.fill()


class LevelMeter(Gtk.DrawingArea):
    """Vúmetro de 5 barras; solo repinta mientras el micrófono transmite."""

    def __init__(self) -> None:
        super().__init__()
        self.set_content_width(40)
        self.set_content_height(26)
        self.set_valign(Gtk.Align.CENTER)
        self.set_halign(Gtk.Align.START)
        self._level = 0.0
        self._active = False
        self._phase = 0.0
        self._timer = 0
        self._patterns = (0.45, 0.82, 0.58, 1.0, 0.68)
        self.set_draw_func(self._draw)
        self.connect("destroy", self._on_destroy)

    def _on_destroy(self, *_args) -> None:
        if self._timer:
            GLib.source_remove(self._timer)
            self._timer = 0

    def set_level(self, level: float, active: bool) -> None:
        self._level = max(0.0, min(1.0, float(level)))
        if active != self._active:
            self._active = active
            self._sync_timer()
        self.queue_draw()

    def _sync_timer(self) -> None:
        if self._active and not self._timer:
            self._timer = GLib.timeout_add(70, self._tick)
        elif not self._active and self._timer:
            GLib.source_remove(self._timer)
            self._timer = 0
            self._phase = 0.0

    def _tick(self) -> bool:
        if not self._active:
            self._timer = 0
            return False
        self._phase += 0.42
        self.queue_draw()
        return True

    def _draw(self, _area, cr: cairo.Context, width: int, height: int) -> None:
        cobalt = _rgb(COBALT)
        bar_w, gap = 4.0, 3.0
        total = 5 * bar_w + 4 * gap
        x0 = (width - total) / 2.0
        cy = height / 2.0
        for i, pat in enumerate(self._patterns):
            if self._active:
                wave = 0.62 + 0.38 * math.sin(self._phase + i * 1.05)
                amp = 0.16 + self._level * 0.95
                bh = 4.0 + 21.0 * min(1.0, amp * pat * wave)
                alpha = 0.95
            else:
                bh = (5.0, 9.0, 6.5, 11.0, 7.5)[i]
                alpha = 0.3
            x = x0 + i * (bar_w + gap)
            _rounded_rect(cr, x, cy - bh / 2.0, bar_w, bh, 2.0)
            cr.set_source_rgba(*cobalt, alpha)
            cr.fill()


class SetupDialog(Gtk.Window):
    """Instrucciones para habilitar v4l2loopback."""

    def __init__(
        self,
        parent: Gtk.Window,
        command: str,
        on_copy: Callable[[str], None],
        on_install: Callable[[], None] | None = None,
    ) -> None:
        super().__init__(title="Activar la cámara virtual", transient_for=parent, modal=True)
        self.set_default_size(470, -1)
        self.set_resizable(False)
        self.add_css_class("setup-dialog")
        self._command = command
        self._on_copy = on_copy
        self._on_install = on_install

        outer = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=14)
        outer.set_margin_top(22)
        outer.set_margin_bottom(22)
        outer.set_margin_start(24)
        outer.set_margin_end(24)

        title = Gtk.Label(label="Activar la cámara virtual", xalign=0)
        title.add_css_class("section-title")
        body = Gtk.Label(
            label=(
                "Para que la cámara del teléfono aparezca como webcam en todas las aplicaciones, "
                "PocketLink usa el módulo v4l2loopback. Instálalo una sola vez con este comando "
                "en una terminal:"
            ),
            xalign=0,
            wrap=True,
            wrap_mode=Pango.WrapMode.WORD_CHAR,
        )
        body.add_css_class("card-sub")

        code = Gtk.Label(label=command, xalign=0, wrap=True, wrap_mode=Pango.WrapMode.CHAR, selectable=True)
        code.add_css_class("code-block")
        outer.append(title)
        outer.append(body)
        outer.append(code)

        note = Gtk.Label(
            label=(
                "El script instala v4l2loopback-dkms y deja cargado «PocketLink Camera» al iniciar. "
                "Cuando termine, vuelve aquí y pulsa «Reintentar» en Estado del sistema."
            ),
            xalign=0,
            wrap=True,
            wrap_mode=Pango.WrapMode.WORD_CHAR,
        )
        note.add_css_class("hint-label")
        outer.append(note)

        buttons = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        buttons.set_halign(Gtk.Align.END)
        copy_btn = Gtk.Button(label="Copiar comando")
        copy_btn.add_css_class("ghost-button")
        copy_btn.connect("clicked", self._on_copy_clicked)
        close_btn = Gtk.Button(label="Cerrar")
        close_btn.add_css_class("ghost-button")
        close_btn.connect("clicked", lambda *_: self.close())
        buttons.append(copy_btn)
        buttons.append(close_btn)
        if on_install is not None:
            install_btn = Gtk.Button(label="Instalar ahora")
            install_btn.add_css_class("primary-button")
            install_btn.set_tooltip_text("Ejecuta el script con permisos de administrador (te pedirá tu contraseña)")
            install_btn.connect("clicked", self._on_install_clicked)
            buttons.append(install_btn)
        outer.append(buttons)
        self.set_child(outer)

    def _on_copy_clicked(self, *_args) -> None:
        self._on_copy(self._command)

    def _on_install_clicked(self, *_args) -> None:
        callback = self._on_install
        self.close()
        if callback is not None:
            callback()


class PocketLinkWindow(Adw.ApplicationWindow):
    def __init__(self, app: "PocketLinkApplication") -> None:
        super().__init__(application=app, title="PocketLink")
        self.app = app
        self.backend: PocketLinkBackend = app.backend
        self.set_default_size(480, 950)
        self.set_size_request(380, 560)
        self.add_css_class("pocketlink-window")
        self._updating = False
        self._refresh_pending = False
        self._last_state: dict | None = None
        self._build_ui()
        self.connect("notify::is-active", self._on_active_changed)
        self.refresh()

    # ------------------------------------------------------------------ construcción
    def _build_ui(self) -> None:
        header = Adw.HeaderBar()
        brand = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        logo_path = ASSETS / "logo.svg"
        logo = Gtk.Image.new_from_file(str(logo_path))
        logo.set_pixel_size(26)
        brand.append(logo)
        brand_label = Gtk.Label(label="PocketLink")
        brand_label.add_css_class("brand-name")
        brand.append(brand_label)
        header.set_title_widget(brand)

        toolbar = Adw.ToolbarView()
        toolbar.add_top_bar(header)

        content = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=14)
        content.add_css_class("content")

        # ---- Héroe
        hero = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        hero.add_css_class("hero")
        top = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        self.hero_kicker = Gtk.Label(label="Sin conexión", xalign=0, hexpand=True)
        self.hero_kicker.add_css_class("hero-kicker")
        self.transport_pill = Gtk.Label(label="Buscando")
        self.transport_pill.add_css_class("transport-pill")
        self.transport_pill.add_css_class("searching")
        self.transport_pill.set_valign(Gtk.Align.CENTER)
        top.append(self.hero_kicker)
        top.append(self.transport_pill)
        self.hero_title = Gtk.Label(label="Buscando tu teléfono…", xalign=0, hexpand=True, wrap=True)
        self.hero_title.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
        self.hero_title.add_css_class("hero-title")
        self.hero_subtitle = Gtk.Label(label="", xalign=0, hexpand=True, wrap=True)
        self.hero_subtitle.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
        self.hero_subtitle.add_css_class("hero-subtitle")
        self.link_canvas = LinkCanvas()
        self.link_canvas.add_css_class("link-canvas")

        pair_box = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=10)
        pair_box.add_css_class("pair-box")
        pair_text = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=0)
        pair_text.set_hexpand(True)
        pair_caption = Gtk.Label(label="Código para vincular por Wi-Fi", xalign=0)
        pair_caption.add_css_class("pair-caption")
        self.pair_code_label = Gtk.Label(label="000 000", xalign=0, selectable=False)
        self.pair_code_label.add_css_class("pair-code")
        pair_text.append(pair_caption)
        pair_text.append(self.pair_code_label)
        self.copy_pair_btn = Gtk.Button()
        self.copy_pair_btn.add_css_class("copy-button")
        self.copy_pair_btn.set_tooltip_text("Copiar código de vinculación")
        self.copy_pair_btn.set_valign(Gtk.Align.CENTER)
        self.copy_pair_btn.set_child(Gtk.Image.new_from_icon_name("edit-copy-symbolic"))
        self.copy_pair_btn.connect("clicked", self._copy_pair_code)
        pair_box.append(pair_text)
        pair_box.append(self.copy_pair_btn)
        self.pair_revealer = Gtk.Revealer()
        self.pair_revealer.set_transition_type(Gtk.RevealerTransitionType.SLIDE_DOWN)
        self.pair_revealer.set_child(pair_box)
        self.pair_revealer.set_reveal_child(True)

        hero.append(top)
        hero.append(self.hero_title)
        hero.append(self.hero_subtitle)
        hero.append(self.link_canvas)
        hero.append(self.pair_revealer)
        content.append(hero)

        # ---- Cabecera de modos
        modes_head = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        modes_head.set_margin_top(2)
        sec_title = Gtk.Label(label="Modos", xalign=0)
        sec_title.add_css_class("section-title")
        sec_hint = Gtk.Label(label="Se controlan desde aquí o desde el teléfono", xalign=1, hexpand=True, wrap=True)
        sec_hint.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
        sec_hint.add_css_class("section-hint")
        modes_head.append(sec_title)
        modes_head.append(sec_hint)
        content.append(modes_head)

        # ---- Micrófono
        mic_card = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        mic_card.add_css_class("card")
        mic_card.add_css_class("card-mic")
        mic_row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=12)
        mic_row.append(self._icon_disc("mic-cream.svg"))
        mic_text = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=1)
        mic_text.set_hexpand(True)
        mic_text.set_valign(Gtk.Align.CENTER)
        mic_title = Gtk.Label(label="Micrófono", xalign=0)
        mic_title.add_css_class("card-title")
        mic_sub = Gtk.Label(label="El micrófono del teléfono, en tu PC.", xalign=0, wrap=True)
        mic_sub.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
        mic_sub.add_css_class("card-sub")
        mic_text.append(mic_title)
        mic_text.append(mic_sub)
        self.mic_switch = Gtk.Switch()
        self.mic_switch.set_valign(Gtk.Align.CENTER)
        self.mic_switch.add_css_class("switch-accent-blue")
        self.mic_switch.set_tooltip_text("Activar el micrófono del teléfono como micrófono del PC")
        self.mic_switch.connect("notify::active", self._on_mic_switch)
        mic_row.append(mic_text)
        mic_row.append(self.mic_switch)
        mic_foot = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        self.mic_meter = LevelMeter()
        self.mic_status = Gtk.Label(label="", xalign=0, hexpand=True, wrap=True)
        self.mic_status.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
        self.mic_status.add_css_class("card-status")
        mic_foot.append(self.mic_meter)
        mic_foot.append(self.mic_status)
        mic_card.append(mic_row)
        mic_card.append(mic_foot)
        content.append(mic_card)

        # ---- Cámara
        cam_card = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        cam_card.add_css_class("card")
        cam_card.add_css_class("card-camera")
        cam_row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=12)
        cam_row.append(self._icon_disc("camera-cream.svg"))
        cam_text = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=1)
        cam_text.set_hexpand(True)
        cam_text.set_valign(Gtk.Align.CENTER)
        cam_title = Gtk.Label(label="Cámara", xalign=0)
        cam_title.add_css_class("card-title")
        cam_sub = Gtk.Label(label="La cámara del teléfono como webcam.", xalign=0, wrap=True)
        cam_sub.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
        cam_sub.add_css_class("card-sub")
        cam_text.append(cam_title)
        cam_text.append(cam_sub)
        self.camera_switch = Gtk.Switch()
        self.camera_switch.set_valign(Gtk.Align.CENTER)
        self.camera_switch.add_css_class("switch-accent-coral")
        self.camera_switch.set_tooltip_text("Activar la cámara del teléfono como cámara virtual")
        self.camera_switch.connect("notify::active", self._on_camera_switch)
        cam_row.append(cam_text)
        cam_row.append(self.camera_switch)
        cam_foot = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        self.camera_status = Gtk.Label(label="", xalign=0, hexpand=True, wrap=True)
        self.camera_status.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
        self.camera_status.add_css_class("card-status")
        self.camera_setup_btn = Gtk.Button(label="Configurar")
        self.camera_setup_btn.add_css_class("ghost-button")
        self.camera_setup_btn.set_valign(Gtk.Align.CENTER)
        self.camera_setup_btn.set_tooltip_text("Cómo activar la cámara virtual v4l2loopback")
        self.camera_setup_btn.connect("clicked", self._open_camera_setup)
        cam_foot.append(self.camera_status)
        cam_foot.append(self.camera_setup_btn)
        cam_card.append(cam_row)
        cam_card.append(cam_foot)
        content.append(cam_card)

        # ---- Dictado
        dict_card = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        dict_card.add_css_class("card")
        dict_card.add_css_class("card-dictation")
        dict_row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=12)
        dict_row.append(self._icon_disc("keyboard-cream.svg"))
        dict_text = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=1)
        dict_text.set_hexpand(True)
        dict_text.set_valign(Gtk.Align.CENTER)
        dict_title = Gtk.Label(label="Dictado", xalign=0)
        dict_title.add_css_class("card-title")
        dict_sub = Gtk.Label(label="Habla y aparece escrito donde tengas el cursor.", xalign=0, wrap=True)
        dict_sub.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
        dict_sub.add_css_class("card-sub")
        dict_text.append(dict_title)
        dict_text.append(dict_sub)
        dict_row.append(dict_text)
        dict_card.append(dict_row)

        action_row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=10)
        self.dictate_button = Gtk.Button()
        self.dictate_button.add_css_class("primary-button")
        self.dictate_button.set_hexpand(True)
        self.dictate_button.set_tooltip_text("Iniciar o detener el dictado continuo en tu teléfono")
        btn_box = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        btn_box.set_halign(Gtk.Align.CENTER)
        btn_box.append(_icon("mic-cream.svg", 18))
        self.dictate_label = Gtk.Label(label="Dictar ahora")
        btn_box.append(self.dictate_label)
        self.dictate_button.set_child(btn_box)
        self.dictate_button.connect("clicked", self._on_dictate_clicked)
        self.keys_box = self._build_keys_box()
        self.keys_box.set_valign(Gtk.Align.CENTER)
        action_row.append(self.dictate_button)
        action_row.append(self.keys_box)
        dict_card.append(action_row)

        self.dictation_status = Gtk.Label(label="", xalign=0, hexpand=True, wrap=True)
        self.dictation_status.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
        self.dictation_status.add_css_class("card-status")
        dict_card.append(self.dictation_status)
        content.append(dict_card)

        # ---- Pie y diagnóstico
        footer = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        footer.set_margin_top(2)
        self.details_button = Gtk.Button(label="Estado del sistema")
        self.details_button.add_css_class("text-button")
        self.details_button.set_tooltip_text("Ver diagnóstico de audio, cámara, atajo y red")
        self.details_button.connect("clicked", self._toggle_details)
        version_label = Gtk.Label(label=f"v{__version__} · USB o Wi-Fi", xalign=1, hexpand=True)
        version_label.add_css_class("footer-label")
        footer.append(self.details_button)
        footer.append(version_label)
        content.append(footer)

        self.diag_box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=9)
        self.diag_box.add_css_class("diag-box")
        self._diag: dict[str, tuple[Gtk.Label, Gtk.Label]] = {}
        for key, name in (
            ("audio", "Micrófono"),
            ("video", "Cámara"),
            ("input", "Inserción"),
            ("shortcut", "Atajo"),
            ("network", "Red"),
            ("code", "Código Wi-Fi"),
        ):
            self._diag[key] = self._diag_row(self.diag_box, name)
        diag_actions = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=8)
        diag_actions.set_margin_top(3)
        retry = Gtk.Button(label="Reintentar")
        retry.add_css_class("ghost-button")
        retry.set_tooltip_text("Volver a detectar audio, cámara, atajo y portapapeles")
        retry.connect("clicked", self._on_retry)
        copy_cmd = Gtk.Button(label="Copiar comando de cámara")
        copy_cmd.add_css_class("ghost-button")
        copy_cmd.connect("clicked", self._on_copy_camera_command)
        diag_actions.append(retry)
        diag_actions.append(copy_cmd)
        self.diag_box.append(diag_actions)
        self.details_revealer = Gtk.Revealer()
        self.details_revealer.set_transition_type(Gtk.RevealerTransitionType.SLIDE_DOWN)
        self.details_revealer.set_child(self.diag_box)
        self.details_revealer.set_reveal_child(False)
        content.append(self.details_revealer)

        clamp = Adw.Clamp()
        clamp.set_maximum_size(540)
        clamp.set_tightening_threshold(420)
        clamp.set_child(content)
        scrolled = Gtk.ScrolledWindow()
        scrolled.add_css_class("scrolled-main")
        scrolled.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        scrolled.set_hexpand(True)
        scrolled.set_vexpand(True)
        scrolled.set_child(clamp)
        toolbar.set_content(scrolled)

        self.toasts = Adw.ToastOverlay()
        self.toasts.set_child(toolbar)
        self.set_content(self.toasts)

    def _icon_disc(self, icon_name: str) -> Gtk.Box:
        disc = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        disc.add_css_class("icon-disc")
        disc.set_size_request(46, 46)
        disc.set_valign(Gtk.Align.CENTER)
        disc.set_halign(Gtk.Align.START)
        icon = _icon(icon_name, 24)
        icon.set_halign(Gtk.Align.CENTER)
        icon.set_valign(Gtk.Align.CENTER)
        icon.set_hexpand(True)
        icon.set_vexpand(True)
        disc.append(icon)
        return disc

    def _build_keys_box(self) -> Gtk.Box:
        box = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=4)
        label = self.app.config.shortcut_binding and _binding_label(self.app.config.shortcut_binding)
        parts = [p.strip() for p in label.split("+")] if label else []
        if not parts:
            parts = ["Ctrl", "Alt", "M"]
        for i, part in enumerate(parts):
            if i:
                sep = Gtk.Label(label="+")
                sep.add_css_class("key-sep")
                box.append(sep)
            key = Gtk.Label(label=part)
            key.add_css_class("key")
            box.append(key)
        box.set_tooltip_text("Atajo global en tu PC")
        return box

    def _diag_row(self, parent: Gtk.Box, name: str) -> tuple[Gtk.Label, Gtk.Label]:
        row = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=7)
        dot = Gtk.Label(label="●")
        dot.add_css_class("dot-warn")
        dot.set_valign(Gtk.Align.START)
        name_label = Gtk.Label(label=name, xalign=0)
        name_label.add_css_class("diag-name")
        name_label.set_size_request(88, -1)
        name_label.set_valign(Gtk.Align.START)
        value = Gtk.Label(label="—", xalign=0, hexpand=True, wrap=True)
        value.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
        value.add_css_class("diag-value")
        row.append(dot)
        row.append(name_label)
        row.append(value)
        parent.append(row)
        return dot, value

    # ------------------------------------------------------------------ acciones
    def _toast(self, message: str, timeout: int = 4) -> None:
        toast = Adw.Toast.new(message)
        toast.set_timeout(timeout)
        self.toasts.add_toast(toast)

    def _run_action(self, factory: Callable, on_success: Callable | None = None) -> None:
        def worker() -> None:
            try:
                result = self.backend.call(factory())
            except Exception as exc:  # noqa: BLE001
                GLib.idle_add(self._action_failed, _clean_error(exc))
            else:
                if on_success:
                    GLib.idle_add(lambda: (on_success(result), False)[1])

        threading.Thread(target=worker, name="pocketlink-gui-action", daemon=True).start()

    def _action_failed(self, message: str) -> bool:
        log.warning("Acción fallida: %s", message)
        self._toast(message, 5)
        self.refresh()
        return False

    def _on_mic_switch(self, switch: Gtk.Switch, _pspec) -> None:
        if self._updating:
            return
        value = switch.get_active()
        self._run_action(lambda: self.backend.set_mic(value))

    def _on_camera_switch(self, switch: Gtk.Switch, _pspec) -> None:
        if self._updating:
            return
        value = switch.get_active()
        self._run_action(lambda: self.backend.set_camera(value))

    def _on_dictate_clicked(self, *_args) -> None:
        self._run_action(self.backend.toggle_dictation)

    def _on_retry(self, *_args) -> None:
        def done(state: dict) -> None:
            video_ok = state.get("sinks", {}).get("video", {}).get("ready")
            self._toast("Cámara virtual detectada" if video_ok else "Diagnóstico actualizado", 3)

        self._run_action(self.backend.refresh_sinks, on_success=done)

    def _on_active_changed(self, *_args) -> None:
        self.link_canvas.set_can_animate(self.is_active())

    def _toggle_details(self, *_args) -> None:
        show = not self.details_revealer.get_reveal_child()
        self.details_revealer.set_reveal_child(show)
        self.details_button.set_label("Ocultar detalles" if show else "Estado del sistema")

    def _copy_pair_code(self, *_args) -> None:
        state = self._last_state or {}
        code = state.get("pairing_code_pretty") or ""
        if code:
            Gdk.Display.get_default().get_clipboard().set(code)
            self._toast("Código de vinculación copiado")

    def _camera_setup_script(self) -> Path | None:
        candidates = [
            data_dir() / "scripts" / "setup-system.sh",
            Path(__file__).resolve().parents[2] / "scripts" / "setup-system.sh",
        ]
        for candidate in candidates:
            if candidate.is_file():
                return candidate
        return None

    def _camera_setup_command(self) -> str:
        script = self._camera_setup_script()
        if script is not None:
            return f"sudo bash {shlex.quote(str(script))}"
        return "sudo apt install v4l2loopback-dkms"

    def _on_copy_camera_command(self, *_args) -> None:
        command = self._camera_setup_command()
        Gdk.Display.get_default().get_clipboard().set(command)
        self._toast("Comando copiado. Pégalo en una terminal.", 4)

    def _open_camera_setup(self, *_args) -> None:
        dialog = SetupDialog(
            self,
            self._camera_setup_command(),
            self._copy_command_from_dialog,
            on_install=self._install_camera_module if self._camera_setup_script() is not None else None,
        )
        dialog.present()

    def _copy_command_from_dialog(self, command: str) -> None:
        Gdk.Display.get_default().get_clipboard().set(command)
        self._toast("Comando copiado. Pégalo en una terminal.", 4)

    def _install_camera_module(self) -> None:
        script = self._camera_setup_script()
        if script is None:
            self._toast("No se encontró scripts/setup-system.sh", 5)
            return
        self._toast("Instalando la cámara virtual… acepta el diálogo de administrador.", 5)

        def worker() -> None:
            ok = False
            message = ""
            try:
                proc = subprocess.run(
                    ["pkexec", "bash", str(script)],
                    capture_output=True,
                    text=True,
                    timeout=420,
                    check=False,
                )
                if proc.returncode == 0:
                    ok = True
                    message = "Cámara virtual instalada. Ya puedes activarla."
                elif proc.returncode in (126, 127):
                    message = "Instalación cancelada."
                else:
                    tail = (proc.stderr or proc.stdout or "").strip().splitlines()
                    detail = tail[-1] if tail else f"código {proc.returncode}"
                    message = f"No se pudo instalar: {detail}"
            except FileNotFoundError:
                message = "No se encontró pkexec. Copia el comando y ejecútalo en una terminal."
            except subprocess.TimeoutExpired:
                message = "La instalación tardó demasiado. Revisa la terminal o inténtalo de nuevo."
            except Exception as exc:  # noqa: BLE001
                message = f"No se pudo instalar: {exc}"
            GLib.idle_add(self._after_camera_install, ok, message)

        threading.Thread(target=worker, name="pocketlink-camera-setup", daemon=True).start()

    def _after_camera_install(self, ok: bool, message: str) -> bool:
        self._toast(message, 6)
        if ok:
            self._run_action(self.backend.refresh_sinks)
            self.refresh()
        return False

    # ------------------------------------------------------------------ refresco
    def schedule_refresh(self) -> None:
        if self._refresh_pending:
            return
        self._refresh_pending = True
        GLib.idle_add(self._do_scheduled_refresh)

    def _do_scheduled_refresh(self) -> bool:
        self._refresh_pending = False
        self.refresh()
        return False

    def _set_status(self, label: Gtk.Label, text: str, css: str = "") -> None:
        label.set_label(text)
        for cls in ("live", "warn"):
            label.remove_css_class(cls)
        if css:
            label.add_css_class(css)

    def _set_diag(self, key: str, ok: bool, text: str) -> None:
        dot, value = self._diag[key]
        dot.remove_css_class("dot-ok")
        dot.remove_css_class("dot-warn")
        dot.add_css_class("dot-ok" if ok else "dot-warn")
        value.set_label(text)

    def refresh(self) -> None:
        try:
            state = self.backend.snapshot()
        except Exception:  # noqa: BLE001
            log.debug("No se pudo tomar una instantánea", exc_info=True)
            return
        self._last_state = state
        conn = state["connection"]
        modes = state["modes"]
        sinks = state["sinks"]
        stats = state["stats"]
        connected = bool(conn.get("connected"))
        transport = conn.get("transport")
        device = conn.get("device") or "Tu teléfono"

        # Héroe
        self.hero_kicker.set_label("Conexión activa" if connected else "Sin conexión")
        self.pair_code_label.set_label(state.get("pairing_code_pretty") or "—")
        self.pair_revealer.set_reveal_child(not connected)
        self.link_canvas.set_connected(connected)
        self.transport_pill.remove_css_class("online")
        self.transport_pill.remove_css_class("searching")
        if connected:
            transport_label = "USB" if transport == "usb" else "Wi-Fi"
            self.transport_pill.set_label(transport_label)
            self.transport_pill.add_css_class("online")
            self.hero_title.set_label(f"{device} está conectado.")
            via = "por USB" if transport == "usb" else "por Wi-Fi"
            android = conn.get("android") or ""
            android_txt = f"Android {android} · " if android else ""
            self.hero_subtitle.set_label(
                f"{android_txt}{via}. Activa un modo aquí o desde el teléfono; seguirá funcionando en cualquier ventana."
            )
        else:
            self.transport_pill.set_label("Buscando")
            self.transport_pill.add_css_class("searching")
            self.hero_title.set_label("Buscando tu teléfono…")
            self.hero_subtitle.set_label(
                "Abre PocketLink en tu teléfono. Se conectará solo por USB o por Wi-Fi; "
                "si es la primera vez por Wi-Fi, te pedirá este código:"
            )

        # Switches (sin disparar acciones)
        self._updating = True
        try:
            self.mic_switch.set_active(bool(modes.get("mic")))
            self.camera_switch.set_active(bool(modes.get("camera")))
        finally:
            self._updating = False

        # Micrófono
        audio = sinks["audio"]
        audio_ready = bool(audio.get("ready"))
        mic_active = bool(modes.get("mic"))
        self.mic_switch.set_sensitive(connected and (audio_ready or mic_active))
        self.mic_meter.set_level(float(stats.get("audio_level") or 0.0), mic_active and connected)
        if not connected:
            self._set_status(self.mic_status, "Conecta tu teléfono para usar el micrófono.")
        elif not audio_ready:
            self._set_status(
                self.mic_status,
                f"Micrófono virtual no disponible: {audio.get('error') or 'error desconocido'}",
                "warn",
            )
        elif mic_active:
            self._set_status(self.mic_status, "En vivo · ya puedes usarlo en cualquier aplicación.", "live")
        else:
            self._set_status(self.mic_status, "Listo como «PocketLink Micrófono».")

        # Cámara
        video = sinks["video"]
        video_ready = bool(video.get("ready"))
        cam_active = bool(modes.get("camera"))
        self.camera_switch.set_sensitive(connected and (video_ready or cam_active))
        self.camera_setup_btn.set_visible(not video_ready)
        if not connected:
            self._set_status(self.camera_status, "Conecta tu teléfono para usar la cámara.")
        elif not video_ready:
            self._set_status(self.camera_status, "Falta habilitar la cámara virtual en tu PC.", "warn")
        elif cam_active and stats.get("video_frames", 0) == 0:
            self._set_status(self.camera_status, "Iniciando cámara en el teléfono…")
        elif cam_active:
            lens = "frontal" if modes.get("camera_lens") == "front" else "trasera"
            res = ""
            if stats.get("video_width") and stats.get("video_height"):
                res = f" · {stats['video_width']}×{stats['video_height']}"
            fps = float(stats.get("video_fps") or 0.0)
            fps_txt = f" · {fps:.0f} fps" if fps >= 1.0 else ""
            self._set_status(
                self.camera_status,
                f"En vivo{fps_txt}{res} · cámara {lens}.",
                "live",
            )
        else:
            dev = video.get("device")
            if dev:
                self._set_status(self.camera_status, f"Lista como webcam en {dev}.")
            else:
                self._set_status(self.camera_status, "Lista como webcam virtual (modo de prueba).")

        # Dictado
        phase = modes.get("dictation_phase") or "idle"
        dict_active = phase in ("starting", "listening", "stopping")
        inp = sinks["input"]
        input_ready = bool(inp.get("ready"))
        self.dictate_button.set_sensitive(connected and (input_ready or dict_active))
        self.dictate_button.remove_css_class("dictating")
        if dict_active:
            self.dictate_button.add_css_class("dictating")
        labels = {
            "starting": "Preparando dictado…",
            "listening": "Detener dictado",
            "stopping": "Deteniendo dictado…",
        }
        self.dictate_label.set_label(labels.get(phase, "Dictar ahora"))
        if not connected:
            self._set_status(self.dictation_status, "Conecta tu teléfono para dictar.")
        elif not input_ready and not dict_active:
            self._set_status(
                self.dictation_status,
                f"No se puede insertar texto: {inp.get('error') or 'revisa /dev/uinput y xclip/wl-copy'}",
                "warn",
            )
        elif phase == "starting":
            self._set_status(self.dictation_status, "Iniciando el dictado en tu teléfono…")
        elif phase == "listening":
            self._set_status(
                self.dictation_status,
                "Dictado activo en segundo plano · pulsa de nuevo el atajo o «Detener dictado» para parar.",
                "live",
            )
        elif phase == "stopping":
            self._set_status(self.dictation_status, "Deteniendo el dictado…")
        else:
            self._set_status(
                self.dictation_status,
                "Listo. Coloca el cursor donde quieras escribir y pulsa «Dictar ahora».",
            )

        # Diagnóstico
        self._set_diag(
            "audio",
            audio_ready,
            "PocketLink_Mic · 48 kHz mono" if audio_ready else str(audio.get("error") or "no disponible"),
        )
        if video_ready:
            if video.get("device"):
                vtext = f"{video['device']} · 1280×720"
            else:
                vtext = str(video.get("description") or "modo de prueba")
        else:
            vtext = str(video.get("error") or "v4l2loopback no disponible")
        self._set_diag("video", video_ready, vtext)
        self._set_diag(
            "input",
            input_ready,
            inp.get("backend") if input_ready else str(inp.get("error") or "no disponible"),
        )
        sc = sinks["shortcut"]
        if sc.get("installed"):
            sctext = f"{sc.get('binding_label')} · atajo global activo"
        elif sc.get("supported"):
            sctext = f"No instalado · {sc.get('binding_label')}"
        else:
            sctext = "Solo disponible automáticamente en GNOME"
        self._set_diag("shortcut", bool(sc.get("installed")), sctext)
        pc = state["pc"]
        self._set_diag(
            "network",
            True,
            f"WebSocket :{pc['port']} · descubrimiento UDP :{pc['discovery_port']} · control :{pc['control_port']}",
        )
        self._set_diag("code", True, f"{state.get('pairing_code_pretty')} (cambia al reiniciar PocketLink)")


def _binding_label(binding: str) -> str:
    from .shortcut import format_binding

    return format_binding(binding)


def _clean_error(exc: BaseException) -> str:
    text = str(exc) or exc.__class__.__name__
    if isinstance(exc, BackendError):
        return text
    if "timed out" in text.lower():
        return "La operación tardó demasiado. Inténtalo de nuevo."
    return text


class PocketLinkApplication(Adw.Application):
    def __init__(self) -> None:
        super().__init__(application_id=APP_ID, flags=Gio.ApplicationFlags.DEFAULT_FLAGS)
        self.window: Gtk.Window | None = None
        self.backend: PocketLinkBackend | None = None
        self.config = None

    def do_activate(self) -> None:  # noqa: N802
        if self.window is not None:
            self.window.present()
            return
        self.config = load_config()
        self.backend = PocketLinkBackend(self.config, notifier=self._on_backend_notify)
        try:
            self.backend.start_thread()
        except BackendError as exc:
            self.window = self._error_window(str(exc))
            self.window.present()
            return
        self.window = PocketLinkWindow(self)
        self.window.present()

    def _on_backend_notify(self) -> None:
        win = self.window
        if isinstance(win, PocketLinkWindow):
            win.schedule_refresh()

    def _error_window(self, message: str) -> Gtk.Window:
        win = Adw.ApplicationWindow(application=self, title="PocketLink")
        win.set_default_size(460, 260)
        win.add_css_class("pocketlink-window")
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        box.set_margin_top(28)
        box.set_margin_bottom(28)
        box.set_margin_start(28)
        box.set_margin_end(28)
        title = Gtk.Label(label="No se pudo iniciar PocketLink", xalign=0, wrap=True)
        title.add_css_class("section-title")
        detail = Gtk.Label(label=message, xalign=0, wrap=True)
        detail.add_css_class("card-sub")
        hint = Gtk.Label(
            label="Comprueba si ya hay otra copia abierta (pocketlink status) y vuelve a intentarlo.",
            xalign=0,
            wrap=True,
        )
        hint.add_css_class("hint-label")
        box.append(title)
        box.append(detail)
        box.append(hint)
        win.set_content(box)
        return win

    def do_startup(self) -> None:  # noqa: N802
        Adw.Application.do_startup(self)
        # Paleta clara propia, independiente del tema oscuro del escritorio.
        Adw.StyleManager.get_default().set_color_scheme(Adw.ColorScheme.FORCE_LIGHT)
        _load_css()

    def do_shutdown(self) -> None:  # noqa: N802
        backend = self.backend
        if backend is not None:
            try:
                backend.stop_thread()
            except Exception:  # noqa: BLE001
                log.debug("Error deteniendo el backend", exc_info=True)
        self.backend = None
        Adw.Application.do_shutdown(self)


def _load_css() -> None:
    display = Gdk.Display.get_default()
    if display is None:
        return
    provider = Gtk.CssProvider()
    css_path = ASSETS / "app.css"
    try:
        provider.load_from_path(str(css_path))
    except Exception:  # noqa: BLE001
        log.warning("No se pudo cargar el CSS de PocketLink", exc_info=True)
        return
    Gtk.StyleContext.add_provider_for_display(display, provider, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)


def run_gui() -> int:
    app = PocketLinkApplication()
    return int(app.run([]))
