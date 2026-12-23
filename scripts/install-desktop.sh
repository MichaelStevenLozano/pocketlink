#!/usr/bin/env bash
# Instala PocketLink para el usuario actual (sin sudo):
#  - ~/.local/share/pocketlink/        código y recursos
#  - ~/.local/bin/pocketlink           lanzador de consola y para el atajo
#  - ~/.local/share/applications/…     entrada en el menú de aplicaciones
#  - ~/.local/share/fonts/pocketlink/  tipografías Bricolage Grotesque + Archivo
#  - atajo global Ctrl+Alt+M en GNOME (dictado)
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="${XDG_DATA_HOME:-$HOME/.local/share}/pocketlink"
BIN_DIR="$HOME/.local/bin"
APPS_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
ICONS_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/icons/hicolor"
FONTS_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/fonts/pocketlink"
WRAPPER="$BIN_DIR/pocketlink"
PYTHON_BIN="${POCKETLINK_PYTHON:-/usr/bin/python3}"

echo "→ Instalando PocketLink en $DEST"
mkdir -p "$DEST/desktop" "$DEST/scripts" "$BIN_DIR" "$APPS_DIR" "$FONTS_DIR" \
         "$ICONS_DIR/256x256/apps" "$ICONS_DIR/512x512/apps" "$ICONS_DIR/scalable/apps"

rm -rf "$DEST/desktop/pocketlink"
cp -r "$HERE/desktop/pocketlink" "$DEST/desktop/"
find "$DEST/desktop/pocketlink" -type d -name '__pycache__' -prune -exec rm -rf {} +
cp "$HERE/scripts/setup-system.sh" "$DEST/scripts/setup-system.sh"
chmod +x "$DEST/scripts/setup-system.sh"

# Iconos y tipografías
cp "$HERE/desktop/pocketlink/assets/icon-256.png" "$ICONS_DIR/256x256/apps/dev.michaellozano.PocketLink.png"
cp "$HERE/desktop/pocketlink/assets/icon-512.png" "$ICONS_DIR/512x512/apps/dev.michaellozano.PocketLink.png"
cp "$HERE/desktop/pocketlink/assets/logo.svg" "$ICONS_DIR/scalable/apps/dev.michaellozano.PocketLink.svg"
cp "$HERE/desktop/pocketlink/assets/fonts/"*.ttf "$HERE/desktop/pocketlink/assets/fonts/"OFL-*.txt "$FONTS_DIR/"
if command -v fc-cache >/dev/null 2>&1; then
    fc-cache -f "$FONTS_DIR" >/dev/null 2>&1 || true
fi

# Lanzador
cat > "$WRAPPER" <<EOF
#!/usr/bin/env bash
export PYTHONPATH="$DEST/desktop\${PYTHONPATH:+:\$PYTHONPATH}"
exec "$PYTHON_BIN" -m pocketlink "\$@"
EOF
chmod +x "$WRAPPER"

# Entrada de menú
cat > "$APPS_DIR/dev.michaellozano.PocketLink.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=PocketLink
Comment=Tu teléfono como micrófono, cámara y dictado para el PC
Exec=$WRAPPER gui
Icon=dev.michaellozano.PocketLink
Terminal=false
Categories=Utility;AudioVideo;Network;
StartupNotify=true
StartupWMClass=PocketLink
EOF
if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database "$APPS_DIR" >/dev/null 2>&1 || true
fi

# Comando absoluto del atajo + configuración inicial
PYTHONPATH="$DEST/desktop" "$PYTHON_BIN" - "$WRAPPER" <<'PY'
import json
import os
import sys
from pathlib import Path

wrapper = sys.argv[1]
from pocketlink.config import config_dir, load_config

path = config_dir() / "config.json"
if path.exists():
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except Exception:
        data = {}
    data["shortcut_command"] = f"{wrapper} dictate toggle"
    # v1.0.0: Ctrl+Alt+D puede estar ocupado por otro componente del escritorio;
    # Ctrl+Alt+M es el atajo por defecto (si el usuario no ha puesto otro).
    if data.get("shortcut_binding") in (None, "", "<Control><Alt>d"):
        data["shortcut_binding"] = "<Control><Alt>m"
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    os.chmod(tmp, 0o600)
    tmp.replace(path)
else:
    cfg = load_config()
    cfg.shortcut_command = f"{wrapper} dictate toggle"
    cfg.save()
PY

if command -v gsettings >/dev/null 2>&1; then
    PYTHONPATH="$DEST/desktop" "$PYTHON_BIN" -m pocketlink setup-shortcut --command "$WRAPPER dictate toggle" || true
fi

echo "✔ PocketLink instalado."
echo "  Ábrelo desde el menú de aplicaciones o ejecuta:  $WRAPPER gui"
echo "  Atajo de dictado: Ctrl + Alt + M"
echo "  Cámara virtual: pulsa «Configurar» en la tarjeta Cámara o ejecuta:  sudo bash $DEST/scripts/setup-system.sh"
