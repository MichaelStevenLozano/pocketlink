#!/usr/bin/env bash
# Instala el APK de PocketLink en el teléfono por ADB y deja listos los permisos de
# micrófono, cámara y notificaciones. El dictado usa el servicio de voz de Google en
# segundo plano, sin teclado ni servicio de accesibilidad.
#
# Uso:
#   scripts/install-android.sh [ruta-al-apk]
# Si hay varios dispositivos conectados:  ANDROID_SERIAL=<serial> scripts/install-android.sh
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="${1:-$HERE/android/app/build/outputs/apk/release/app-release.apk}"
PKG="com.michaellozano.pocketlink"
ADB="${ADB:-$(command -v adb || true)}"

if [[ -z "$ADB" || ! -x "$ADB" ]]; then
    echo "No se encontró adb en el PATH." >&2
    exit 1
fi
if [[ ! -f "$APK" ]]; then
    echo "No existe el APK: $APK" >&2
    echo "Compílalo con: (cd android && ./gradlew assembleRelease)" >&2
    exit 1
fi

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
    mapfile -t DEVICES < <("$ADB" devices | awk 'NR>1 && $2=="device" {print $1}')
    if [[ "${#DEVICES[@]}" -eq 1 ]]; then
        export ANDROID_SERIAL="${DEVICES[0]}"
    else
        echo "Hay ${#DEVICES[@]} dispositivos conectados. Elige uno con ANDROID_SERIAL=…" >&2
        printf '  %s\n' "${DEVICES[@]}"
        exit 1
    fi
fi
echo "→ Instalando en $ANDROID_SERIAL"
"$ADB" install -r "$APK" | tail -1

echo "→ Concediendo permisos"
"$ADB" shell pm grant "$PKG" android.permission.RECORD_AUDIO 2>/dev/null || true
"$ADB" shell pm grant "$PKG" android.permission.CAMERA 2>/dev/null || true
"$ADB" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

echo "→ Abriendo PocketLink"
"$ADB" shell am start -n "$PKG/.MainActivity" >/dev/null
echo "✔ Listo. PocketLink se conectará solo con la app de escritorio abierta (USB o Wi-Fi)."
