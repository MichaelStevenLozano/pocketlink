# PocketLink

**Tu teléfono Android como micrófono, cámara web y dictado para tu PC Linux.** Dos aplicaciones ligeras que se encuentran solas por USB o por Wi-Fi, sin nube y sin cuentas.

<p align="center">
  <img src="docs/capturas/escritorio-conectado.png" width="390" alt="PocketLink en el escritorio, conectado y con micrófono y cámara activos">
  &nbsp;&nbsp;
  <img src="docs/capturas/telefono-conectado.png" width="230" alt="PocketLink en el teléfono, conectado y con micrófono y cámara activos">
</p>

| Función | Qué hace |
|---|---|
| **Micrófono** | Envía el micro del teléfono a PipeWire/PulseAudio como fuente virtual **`PocketLink_Mic`** (48 kHz, mono, PCM s16le, paquetes de 20 ms). Cualquier app de videollamada, grabación o navegador la ve como un micrófono más. |
| **Cámara** | Codifica en el teléfono con **Camera2 + MediaCodec H.264 por hardware** y el PC lo publica en tiempo real como webcam **`/dev/video10`** («PocketLink Camera») con **v4l2loopback**. Incluye vista previa, cámara frontal/trasera, 720p/480p y giro automático al rotar el teléfono. |
| **Dictado** | Pulsas **Ctrl + Alt + M** en el PC (o el botón *Dictar ahora*), el teléfono abre una pantalla de dictado con **Gboard**, pulsa su micrófono automáticamente y lo que hablas se escribe en **la ventana que tengas enfocada** en el PC. |
| **Conexión directa** | **USB** con `adb reverse` y emparejamiento automático, o **Wi-Fi** con descubrimiento UDP y un código de 6 dígitos la primera vez. |
| **Ligero y optimizado** | APK release de **0,44 MiB** (sin AndroidX ni Compose), sin imagen ni vídeo en el PC cuando no se usan, backend asíncrono, cola acotada y descarte inteligente de fotogramas. |

> **Estado de la cámara virtual en este equipo:** el código de cámara (Camera2 → H.264 → ffmpeg → v4l2loopback) está implementado y probado de extremo a extremo con teléfono real usando el sumidero de prueba `POCKETLINK_VIDEO_SINK` (archivo JPEG) porque el módulo de kernel `v4l2loopback` no estaba instalado y cargarlo requiere permisos de administrador. En este PC falta ejecutar una vez `sudo bash ~/.local/share/pocketlink/scripts/setup-system.sh` (o pulsar **Cámara → Configurar → Instalar ahora** y escribir la contraseña). El micrófono y el dictado sí están funcionando en el modo real. Más detalles en [Cámara virtual](#3-cámara-virtual-una-sola-vez-con-sudo).

---

## Capturas

| Teléfono · conectado | Teléfono · dictado con Gboard | Teléfono · horizontal |
|---|---|---|
| <img src="docs/capturas/telefono-conectado.png" width="230"> | <img src="docs/capturas/telefono-dictado.png" width="230"> | <img src="docs/capturas/telefono-horizontal.png" width="520"> |

La interfaz del teléfono se construye una sola vez; al girar pasa de una columna a dos columnas (cámara a la derecha) sin recrear actividades, de modo que la vista previa y el streaming sobreviven a la rotación.

---

## Arquitectura

```
┌────────────────────────────── Teléfono (Android 8+) ──────────────────────────────┐
│  MainActivity · interfaz adaptable (vistas nativas, sin AndroidX)                  │
│  LinkService (primer plano)                                                        │
│  LinkEngine ── WebSocket (JSON + tramas binarias) ── OkHttp                        │
│     ├── AudioStreamer   AudioRecord 48 kHz mono → 20 ms/PCM s16le                  │
│     ├── CameraStreamer  Camera2 → MediaCodec H.264 (Surface) → NALs Annex-B        │
│     └── DictationActivity + GboardAccessibilityService → texto de Gboard            │
│  Descubrimiento UDP 47801 (beacon del PC) · PairingReceiver (ADB)                  │
└────────────────────────────────────────────────────────────────────────────────────┘
                 ▲  USB: adb reverse tcp:47800 → 127.0.0.1:47800
                 │  Wi-Fi: ws://IP-del-PC:47800/ws (misma red local)
┌────────────────────────────── PC (Linux + GTK 4) ─────────────────────────────────┐
│  pocketlink gui (Libadwaita)  ──▶  PocketLinkBackend (asyncio + aiohttp)           │
│     ├── AudioSink: module-pipe-source vía libpulse (ctypes) → «PocketLink_Mic»     │
│     ├── VideoService: ffmpeg -f h264 -i pipe:0 → transpose/scale/pad → v4l2loopback│
│     ├── DictationInjector: portapapeles (wl-copy/xclip) + teclado /dev/uinput     │
│     ├── AdbBridge: adb track-devices, reverse y emparejamiento automático          │
│     ├── DiscoveryBeacon: beacon UDP cada 2 s solo mientras no hay teléfono         │
│     └── HTTP de control local 127.0.0.1:47802 (CLI y atajo)                        │
└────────────────────────────────────────────────────────────────────────────────────┘
```

### Protocolo

* **Autenticación:** el PC guarda un token aleatorio de 256 bits en `~/.config/pocketlink/config.json` (permisos `600`). El teléfono lo recibe por USB (broadcast ADB `com.michaellozano.pocketlink.PAIR`) o lo obtiene al canjear el código de 6 dígitos de la sesión (`pair_required` → `pair` → `paired` + `auth_ok`). El código cambia en cada arranque del PC.
* **Control (texto JSON):** `hello`, `pair`, `auth_ok`, `status`, `audio_start/stop`, `video_start/stop`, `dictation_state/update/done/cancel`, `cmd` (PC → teléfono) y `error`.
* **Medios (binario):**
  * Audio: `[0x01][seq u32 BE][PCM s16le]` — 20 ms = 1920 bytes.
  * Vídeo: `[0x02][flags u8][pts u32 BE][longitud u32 BE][H.264 Annex-B]` — `flags & 1` = keyframe; el codificador antepone SPS/PPS a los keyframes cuando hace falta. El PC espera un keyframe antes de alimentar un pipeline ffmpeg recién iniciado.
* **Puertos:** `47800/tcp` WebSocket (escucha en `0.0.0.0`), `47801/udp` descubrimiento, `47802/tcp` control local (solo `127.0.0.1`).

### Decisiones de diseño y rendimiento

* **Audio sin códecs:** PCM directo a un FIFO mediante `module-pipe-source`; cero CPU de codificación y latencia de milisegundos. El FIFO se limita a ~85 ms y se descarta audio viejo antes que acumular retraso.
* **Vídeo con hardware del teléfono:** Camera2 entrega directamente a la superficie del `MediaCodec`; el teléfono no toca píxeles. El PC solo decodifica cuando la cámara está activa. La vista previa de la app es opcional en la sesión de cámara: al pasar a segundo plano se reinicia sin superficie de vista previa y el streaming continúa. En saturación se descartan P-frames y se conserva el keyframe.
* **Bajo consumo en reposo:** sin teléfono conectado solo se emite un beacon UDP cada 2 s; con el teléfono conectado no se emite beacon. La GUI no tiene animaciones en reposo (la ilustración del enlace solo se anima mientras busca). `adb track-devices` evita sondeos periódicos.
* **Inserción de texto sin root ni diálogos del portal:** `/dev/uinput` (con ACL de la sesión) crea un teclado virtual; el texto se pega con Ctrl+V usando el portapapeles, que se restaura al terminar. Se envían solo los fragmentos nuevos y los retrocesos necesarios cuando Gboard corrige. Si prefieres terminales, `paste_shortcut` admite `"ctrl+shift+v"`.
* **Gboard de verdad:** no se sustituye por otro reconocedor. Un `AccessibilityService` propio busca el botón de dictado por voz de Gboard (id/descripción), lo pulsa y, como respaldo, toca su posición en la barra de herramientas mediante gesto.

---

## Instalación

### Requisitos

**PC Linux**
* Python 3.10+ con `gi` (PyGObject), GTK 4 y Libadwaita 1 (`gir1.2-gtk-4.0`, `gir1.2-adw-1`), `aiohttp`, `libpulse0` (PipeWire o PulseAudio).
* `ffmpeg`, `wl-clipboard` (Wayland) o `xclip` (X11), `gsettings` (GNOME) para el atajo.
* `/dev/uinput` accesible por tu usuario (Ubuntu lo concede con ACL de sesión; el script de sistema añade una regla udev).
* Opcional: `adb` (Android platform-tools) para conexión USB automática.
* Para la cámara: `v4l2loopback-dkms` (lo instala el script de sistema).

En Ubuntu 24.04/26.04:

```bash
sudo apt install python3-gi gir1.2-gtk-4.0 gir1.2-adw-1 python3-aiohttp \
  ffmpeg wl-clipboard libpulse0 adb
```

**Teléfono:** Android 8.0 o superior (probado en Infinix X669, Android 12), **Gboard** instalado y activo como teclado.

### 1. Aplicación de escritorio

```bash
git clone https://github.com/MichaelStevenLozano/pocketlink.git
cd pocketlink
./scripts/install-desktop.sh
pocketlink gui
```

El instalador copia la app a `~/.local/share/pocketlink`, crea el lanzador `~/.local/bin/pocketlink`, la entrada de menú, los iconos, las fuentes Bricolage Grotesque + Archivo, la configuración inicial y el atajo global **Ctrl + Alt + M** en GNOME (respetando tus otros atajos personalizados).

### 2. Aplicación Android

Opción A — APK de la release:

```bash
# Descarga el APK desde la pestaña Releases de este repositorio y luego:
ANDROID_SERIAL=<serial> scripts/install-android.sh ruta/a/pocketlink-1.0.0.apk
```

Opción B — compilar desde el código (JDK 17, Android SDK 35):

```bash
cd android
./gradlew assembleRelease     # usa android/key.properties si existe; si no, firma de depuración
cd ..
ANDROID_SERIAL=<serial> scripts/install-android.sh
```

`install-android.sh` instala el APK, concede micrófono, cámara, notificaciones, dibujo sobre otras apps, activa el servicio de accesibilidad de PocketLink (conservando los que ya tuvieras) e intenta conceder el micrófono a Gboard. Si hay un solo dispositivo conectado no hace falta indicar `ANDROID_SERIAL`.

En un teléfono nuevo también puedes hacerlo a mano: abre la app y pulsa **Permisos**; en la tarjeta *Dictado*, **Configurar** te lleva a Accesibilidad y a «Mostrar sobre otras apps»; la primera vez que uses el micrófono de Gboard acepta su permiso.

### 3. Cámara virtual (una sola vez, con sudo)

```bash
sudo bash ~/.local/share/pocketlink/scripts/setup-system.sh
```

O desde la app: tarjeta **Cámara → Configurar → Instalar ahora** (pide la contraseña con `pkexec`; también puedes copiar el comando).

El script instala `v4l2loopback-dkms`, configura `/etc/modprobe.d/pocketlink-v4l2loopback.conf` con `video_nr=10`, `card_label="PocketLink Camera"` y `exclusive_caps=1`, añade reglas udev para `uinput` y la cámara, y carga el módulo. Tras ello, en **Estado del sistema → Reintentar** la cámara aparece como `/dev/video10` y cualquier aplicación (Zoom, Meet, OBS, navegador, Cheese…) puede seleccionarla como webcam.

> Si Secure Boot está activo y el módulo DKMS no está firmado, la carga puede fallar; el script lo indica. Si ya tenías `v4l2loopback` cargado con otras opciones y estaba en uso, reinicia la sesión para aplicar la etiqueta.

---

## Uso

### Conectar

1. Abre PocketLink en el PC y en el teléfono (con el PC abierto, el teléfono se conecta solo).
2. **USB:** activa *Depuración USB* y conecta el cable. Mientras el PC está abierto, `AdbBridge` detecta el dispositivo, ejecuta `adb reverse tcp:47800 tcp:47800` y envía la configuración al instante. La píldora del teléfono muestra **Conectado · USB**.
3. **Wi-Fi:** ambos en la misma red local. El PC emite un beacon UDP; el teléfono lo escucha y, la primera vez, pide el **código de 6 dígitos** que aparece en la tarjeta superior del PC. Al canjearlo guarda el token y las siguientes veces se conecta solo. Si hay cable USB y Wi-Fi a la vez, el PC pasa automáticamente a USB.

### Micrófono y cámara

Activa los interruptores en el teléfono o en el PC; ambos lados se mantienen sincronizados. Puedes usar los dos a la vez. Con la app en segundo plano el servicio en primer plano del teléfono sigue emitiendo (la vista previa se desconecta y el vídeo continúa; al volver, la vista previa se reengancha).

* En el PC, la fuente de entrada es **`PocketLink Micrófono`** (`PocketLink_Mic`) y la cámara es **`PocketLink Camera`** (`/dev/video10`, 1280×720).
* En el teléfono puedes alternar **Trasera / Delantera** y **720p / 480p**. El vídeo se envía siempre en orientación corregida según cómo sostengas el teléfono: en horizontal llena 16:9; en vertical se muestra centrado con barras laterales para no deformar.
* Si el teléfono está en vertical, la vista previa se recorta al centro para llenar la tarjeta; el flujo que llega al PC conserva la imagen completa.

### Dictado

1. Coloca el cursor en cualquier campo de texto del PC (navegador, editor, chat…).
2. Pulsa **Ctrl + Alt + M** o el botón **Dictar ahora**. El teléfono muestra *Habla ahora* con Gboard abierto; el servicio de accesibilidad pulsa el micrófono de Gboard por ti.
3. Habla. Gboard va insertando el texto y PocketLink lo escribe en la ventana activa del PC; las correcciones de Gboard se aplican con retrocesos.
4. Pulsa **Listo** en el teléfono o vuelve a pulsar **Ctrl + Alt + M**. El portapapeles anterior se restaura y, si el micrófono estaba transmitiendo, se reanuda automáticamente.

Si el teléfono está bloqueado o Android impide abrir la actividad en segundo plano, PocketLink usa una notificación de pantalla completa / heads-up como respaldo (para ello conviene tener activado *Mostrar sobre otras apps*). El teléfono debe estar desbloqueado para que Gboard pueda dictar.

### CLI

```bash
pocketlink status                         # resumen legible
pocketlink status --json                  # estado completo
pocketlink dictate toggle                 # iniciar/detener dictado (lo usa el atajo)
pocketlink control mic_on
pocketlink control camera_on
pocketlink control dictate_start
pocketlink control refresh                # redetecta cámara, audio y atajo
pocketlink control rotate_pair_code
pocketlink pair-code                      # código Wi-Fi actual
pocketlink doctor                         # diagnóstico de requisitos
pocketlink daemon                         # backend sin interfaz gráfica
pocketlink setup-shortcut / remove-shortcut
```

### Configuración y rutas

| Ruta | Contenido |
|---|---|
| `~/.config/pocketlink/config.json` | `pc_id`, `pc_name`, `auth_token`, `pair_code`, puertos, atajo, `paste_shortcut`, `video_device` opcional. Permisos `600`. |
| `~/.cache/pocketlink/pocketlink.log` | Registro rotativo del PC. |
| `/run/user/<uid>/pocketlink/` | FIFO del micrófono e índice del módulo de audio. |
| `~/.local/share/pocketlink/` | Código instalado, recursos y `scripts/setup-system.sh`. |

Variables útiles: `POCKETLINK_NO_ADB=1` (desactiva el puente USB), `POCKETLINK_NO_DISCOVERY=1`, `POCKETLINK_NO_SHORTCUT=1`, `POCKETLINK_VIDEO_SINK=/ruta.jpg` (sumidero de pruebas), `POCKETLINK_GUI_APP_ID` (pruebas aisladas). El atajo se cambia editando `shortcut_binding` en `config.json` y ejecutando `pocketlink setup-shortcut` (o desde Ajustes de teclado de GNOME).

---

## Rendimiento medido

Mediciones reales en el equipo de desarrollo (HP Victus, Ubuntu 26.04, Infinix X669 Android 12; red Wi-Fi 5 GHz y USB):

| Escenario | Resultado |
|---|---|
| APK release firmado | **465 652 bytes (0,44 MiB)** |
| App de escritorio (GUI + backend) en reposo, conectada por USB | **PSS 78,8 MB** (RSS 168,7 MB, en su mayoría bibliotecas GTK compartidas), **0,0 % de CPU** en 10 s |
| Backend sin GUI (`pocketlink daemon`) | ~47 MB RSS; ~0,6 % CPU mientras transmitía audio y vídeo de prueba |
| Teléfono en reposo / transmitiendo audio y vídeo | PSS ~58 MB / ~53 MB |
| Vídeo 720p30 (prueba real, 1280×720) | **29–30 fps sostenidos, 0 fotogramas descartados** en USB y Wi-Fi |
| Audio | 48 kHz mono, paquetes de 20 ms; capturado sin pérdidas desde `PocketLink_Mic` con `pw-record` |
| Decodificación en PC con cámara activa | ~24 % de un núcleo con `ffmpeg` y salida JPEG de prueba (la salida v4l2loopback evita recodificar a JPEG, por lo que el coste real será menor) |
| Rotación y segundo plano | El vídeo se reinicia en ~1 s con la nueva orientación; al pulsar Inicio el streaming continúa y al volver se reengancha la vista previa |

El consumo de CPU en reposo es prácticamente nulo; solo aparece al activar cámara (decodificación H.264 en el PC) o dictado (pulsos de teclado/portapapeles). En el teléfono la codificación H.264 es por hardware.

---

## Pruebas

```bash
cd desktop
PYTHONPATH=. python3 -m unittest discover -s tests -v
# 18 pruebas: protocolo, inyección de texto con diferencias/retrocesos/cancelación,
# filtros de rotación, backend completo (emparejamiento, audio, vídeo, comandos,
# dictado, código de vinculación) -> OK
```

Además se verificó en vivo con el teléfono y el PC reales:

* Conexión USB automática (reverse + broadcast) y Wi-Fi (beacon + token), con failover al conectar el cable.
* Micrófono: 86 paquetes en 1,72 s, captura posterior con `pw-record` desde `PocketLink_Mic` (RMS 278, señal de sala).
* Cámara: 720p30, 29,8 fps, 0 descartes, salida JPEG actualizada en tiempo real; cambio frontal/trasera (rotación 270°) y 480p; rotación de pantalla mientras transmitía; streaming con la app en segundo plano y reenganche de la vista previa.
* Dictado: iniciado desde el PC y desde el teléfono; Gboard pulsado automáticamente (`PocketLinkA11y: Micrófono de Gboard pulsado (desc, intento 1)`); texto inyectado en una ventana enfocada, correcciones con retrocesos, parada con atajo y con «Listo»; el micrófono se suspende y se reanuda; la cámara sigue activa durante el dictado.
* GUI: interruptores y botón de dictado accionados con clics reales sobre la ventana; estado y diagnóstico actualizados.

La ruta ffmpeg→v4l2loopback no pudo abrirse contra un `/dev/video10` real en este equipo porque el módulo no está cargado y no hay sudo no interactivo; se validó con el mismo pipeline y el sumidero de prueba, y el script de instalación deja el módulo configurado.

---

## Skills de skills.sh utilizados

Se instalaron con `npx skills add` y quedaron registrados en `skills-lock.json` (y en `.agents/skills/`):

| Skill | Origen | Instalaciones | Commit | Aplicación en PocketLink |
|---|---|---|---|---|
| `frontend-design` | `anthropics/skills` | 1,3 M | `719bc4d` | Dirección visual propia: papel cálido + tinta + cobalto/coral, tipografías Bricolage Grotesque y Archivo, ilustración del enlace; se evitó el cliché de fondo casi negro con verde ácido. |
| `web-design-guidelines` | `vercel-labs/agent-skills` | 1 M | `18e8440` | Contraste, foco visible, etiquetas accesibles en interruptores y botones, estados de error/éxito, áreas táctiles de 48 dp, textos de ayuda claros. |
| `performance-optimization` | `addyosmani/agent-skills` | 99,1 K | `702dac3` | Medir antes/después, evitar trabajo innecesario (vistas nativas, sin AndroidX, APK 0,44 MiB), colas acotadas y descarte de fotogramas, GPU/hardware en el teléfono, animaciones solo cuando aportan estado, presupuesto de CPU en reposo. |
| `mobile-app-ui-design` | `ceorkm/mobile-app-ui-design` | 16,2 K | `0ad61f0` | Jerarquía tipográfica de 2 familias, regla 60/30/10, rejilla de 4/8 pt, CTA en zona de pulgar, tarjetas por módulo con color funcional, estados de conexión/permiso/cámara no disponible. |

---

## Estructura del repositorio

```
pocketlink/
├── android/                         App Android (Kotlin, Gradle 8.9, AGP 8.7.3, SDK 35)
│   └── app/src/main/java/com/michaellozano/pocketlink/
│       ├── MainActivity.kt          Tablero adaptable
│       ├── LinkEngine.kt            Conexión, descubrimiento, medios y dictado
│       ├── AudioStreamer.kt         AudioRecord → PCM 20 ms
│       ├── CameraStreamer.kt        Camera2 + MediaCodec H.264
│       ├── DictationActivity.kt     Pantalla de dictado con Gboard
│       ├── GboardAccessibilityService.kt
│       ├── LinkService.kt           Servicio en primer plano y notificaciones
│       ├── PairingReceiver.kt       Configuración por ADB
│       ├── Dialogs.kt · Prefs.kt · Models.kt · PocketLinkApp.kt
│       └── ui/                      Vistas dibujadas a medida y DashboardLayout
├── desktop/
│   ├── pocketlink/                  Paquete Python (backend, GUI, audio, vídeo, etc.)
│   ├── tests/                       18 pruebas unittest
│   └── pyproject.toml
├── scripts/
│   ├── install-desktop.sh           Instalador de usuario
│   ├── install-android.sh           Instalación y permisos por ADB
│   └── setup-system.sh              v4l2loopback + udev (sudo, una vez)
├── docs/capturas/                   Capturas usadas en este README
├── skills-lock.json · .agents/skills/
├── LICENSE                          MIT
└── README.md
```

---

## Solución de problemas

* **«Falta habilitar la cámara virtual» / no aparece `/dev/video10`:** ejecuta `sudo bash ~/.local/share/pocketlink/scripts/setup-system.sh` y pulsa *Reintentar* en Estado del sistema. Comprueba `lsmod | grep v4l2loopback` y `cat /sys/class/video4linux/video*/name`.
* **El teléfono no se conecta por Wi-Fi:** deben estar en la misma subred (sin aislamiento de clientes). El puerto UDP 47801 debe permitir broadcast. Si el código caducó, reinicia la app del PC (el código cambia en cada arranque); el token ya emparejado sigue siendo válido.
* **El dictado no abre Gboard solo:** activa el servicio de accesibilidad de PocketLink y «Mostrar sobre otras apps» desde *Dictado → Configurar*. Si Gboard pide permiso de micrófono la primera vez, acéptalo. Como alternativa manual, toca el micrófono de Gboard: el texto se reenvía igualmente.
* **El dictado no escribe en una terminal:** algunas terminales usan Ctrl+Shift+V; pon `"paste_shortcut": "ctrl+shift+v"` en `config.json` y reinicia PocketLink. Los campos de contraseña suelen bloquear el pegado por diseño.
* **El atajo no responde:** comprueba `gsettings get org.gnome.settings-daemon.plugins.media-keys custom-keybindings` y que `~/.local/bin/pocketlink dictate toggle` funcione en una terminal. En escritorios que no sean GNOME, asigna ese comando manualmente a una tecla.
* **`/dev/uinput` sin permisos:** el script de sistema instala la regla udev; si no, añade tu usuario al grupo `input` o vuelve a iniciar sesión.
* **Pantalla del teléfono apagada:** el servicio en primer plano sigue emitiendo cámara/micrófono; para dictar, el teléfono debe estar desbloqueado.

---

## Privacidad y seguridad

* Todo ocurre en tu red local; no hay servidores, cuentas ni telemetría.
* El WebSocket exige el token de 256 bits; un dispositivo nuevo necesita el código de 6 dígitos que se muestra solo en el PC y que cambia al reiniciar. Hay límite de 5 intentos por conexión y se puede rotar el código desde la CLI o la GUI.
* El servicio de accesibilidad solo actúa cuando la pantalla de dictado de PocketLink está abierta y busca el botón de dictado de Gboard.
* El puerto de control (`47802`) escucha solo en `127.0.0.1`.
* El portapapeles se restaura al terminar cada dictado.

## Licencia

Código bajo licencia [MIT](LICENSE). Tipografías **Bricolage Grotesque** y **Archivo** bajo SIL Open Font License 1.1 (incluidas en `desktop/pocketlink/assets/fonts/` y `android/app/src/main/res/font/`). Las skills de terceros conservan sus licencias y autores originales.
