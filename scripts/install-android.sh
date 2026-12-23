#!/usr/bin/env bash
# Instala el APK de PocketLink en el teléfono por ADB y deja listos los permisos,
# el servicio de accesibilidad (para que Gboard se abra solo) y el inicio sobre otras apps.
#
# Uso:
#   scripts/install-android.sh [ruta-al-apk]
# Si hay varios dispositivos conectados:  ANDROID_SERIAL=<serial> scripts/install-android.sh
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="${1:-$HERE/android/app/build/outputs/apk/release/app-release.apk}"
PKG="com.michaellozano.pocketlink"
COMPONENT="$PKG/$PKG.GboardAccessibilityService"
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
"$ADB" shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow 2>/dev/null || true
"$ADB" shell appops set "$PKG" USE_FULL_SCREEN_INTENT allow 2>/dev/null || true
# Permiso de micrófono para Gboard (si la app lo permite por ADB)
"$ADB" shell pm grant com.google.android.inputmethod.latin android.permission.RECORD_AUDIO 2>/dev/null || true

echo "→ Activando el servicio de accesibilidad de PocketLink"
CURRENT="$("$ADB" shell settings get secure enabled_accessibility_services | tr -d '\r')"
if [[ -z "$CURRENT" || "$CURRENT" == "null" ]]; then
    NEW="$COMPONENT"
elif [[ ":$CURRENT:" == *":$COMPONENT:"* ]]; then
    NEW="$CURRENT"
else
    NEW="$CURRENT:$COMPONENT"
fi
"$ADB" shell settings put secure enabled_accessibility_services "$NEW"
"$ADB" shell settings put secure accessibility_enabled 1

echo "→ Abriendo PocketLink"
"$ADB" shell am start -n "$PKG/.MainActivity" >/dev/null
echo "✔ Listo. PocketLink se conectará solo con la app de escritorio abierta (USB o Wi-Fi)."
