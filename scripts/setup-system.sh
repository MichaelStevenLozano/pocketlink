#!/usr/bin/env bash
# PocketLink · habilita la cámara virtual (v4l2loopback) y el teclado virtual (uinput).
# Ejecutar una sola vez con permisos de administrador:
#     sudo bash scripts/setup-system.sh
set -euo pipefail

if [[ "${EUID:-$(id -u)}" -ne 0 ]]; then
    echo "PocketLink necesita permisos de administrador para instalar v4l2loopback." >&2
    echo "Ejecútalo así:  sudo bash \"$0\"" >&2
    exit 1
fi

have() { command -v "$1" >/dev/null 2>&1; }
KVER="$(uname -r)"

echo "[1/4] Instalando el módulo v4l2loopback…"
if have apt-get; then
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -qq || true
    # En algunos kernels recientes las cabeceras exactas no existen en los repos;
    # el primer intento las pide y el segundo continúa con lo que haya disponible.
    if ! apt-get install -y "linux-headers-${KVER}" v4l2loopback-dkms v4l2loopback-utils; then
        apt-get install -y v4l2loopback-dkms v4l2loopback-utils
    fi
elif have dnf; then
    dnf install -y v4l2loopback kmod
elif have pacman; then
    pacman -S --noconfirm v4l2loopback-dkms linux-headers
elif have zypper; then
    zypper --non-interactive install v4l2loopback-kmp-default
else
    echo "No reconozco el gestor de paquetes. Instala v4l2loopback-dkms a mano y vuelve a ejecutar el script." >&2
    exit 1
fi

echo "[2/4] Configurando carga automática y permisos…"
mkdir -p /etc/modules-load.d /etc/modprobe.d /etc/udev/rules.d
cat > /etc/modules-load.d/pocketlink-v4l2loopback.conf <<'EOF'
v4l2loopback
EOF
cat > /etc/modules-load.d/pocketlink-uinput.conf <<'EOF'
uinput
EOF
cat > /etc/modprobe.d/pocketlink-v4l2loopback.conf <<'EOF'
options v4l2loopback video_nr=10 card_label="PocketLink Camera" exclusive_caps=1 max_width=1920 max_height=1080
EOF
cat > /etc/udev/rules.d/99-pocketlink.rules <<'EOF'
# Teclado virtual de PocketLink (uinput) accesible para la sesión gráfica
KERNEL=="uinput", GROUP="input", MODE="0660", OPTIONS+="uaccess"
# Cámara virtual de PocketLink accesible para la sesión gráfica
SUBSYSTEM=="video4linux", KERNEL=="video*", ATTR{name}=="PocketLink Camera", GROUP="video", MODE="0660", TAG+="uaccess"
EOF
udevadm control --reload-rules 2>/dev/null || true
modprobe uinput 2>/dev/null || true

echo "[3/4] Cargando v4l2loopback…"
# Si ya estaba cargado sin nuestras opciones, intentamos recargarlo.
if lsmod 2>/dev/null | grep -q '^v4l2loopback'; then
    if ! modprobe -r v4l2loopback 2>/dev/null; then
        echo "Aviso: v4l2loopback ya estaba en uso; se aplicarán las opciones nuevas al reiniciar."
    fi
fi
if ! modprobe v4l2loopback; then
    echo "No se pudo cargar v4l2loopback." >&2
    echo "Suele faltar linux-headers-${KVER} o Secure Boot está bloqueando el módulo DKMS." >&2
    echo "Instala las cabeceras, firma el módulo (mokutil) o desactiva Secure Boot y vuelve a intentarlo." >&2
    exit 1
fi
udevadm trigger --subsystem-match=video4linux 2>/dev/null || true

echo "[4/4] Comprobando el dispositivo…"
DEV=""
for namefile in /sys/class/video4linux/video*/name; do
    [[ -r "$namefile" ]] || continue
    if grep -qi 'PocketLink Camera' "$namefile"; then
        DEV="/dev/$(basename "$(dirname "$namefile")")"
        break
    fi
done
if [[ -n "$DEV" ]]; then
    echo "✔ Cámara virtual lista: ${DEV} (etiqueta «PocketLink Camera»)"
else
    echo "Aviso: el módulo se cargó pero aún no aparece «PocketLink Camera»." >&2
    echo "Si ya había otro v4l2loopback en uso, reinicia la sesión y ejecuta de nuevo el script." >&2
fi
echo "Abre PocketLink y pulsa «Reintentar» en «Estado del sistema» si ya estaba abierto."
