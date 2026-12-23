# PocketLink

**Tu teléfono Android como micrófono, cámara web y dictado para tu PC Linux.** Dos aplicaciones ligeras que se encuentran solas por USB o por Wi-Fi, sin nube y sin cuentas.

<p align="center">
  <img src="docs/capturas/escritorio-conectado.png" width="390" alt="PocketLink en el escritorio, conectado y con micrófono y cámara activos">
  &nbsp;&nbsp;
  <img src="docs/capturas/telefono-conectado.png" width="230" alt="PocketLink en el teléfono, conectado y con micrófono y cámara activos">
</p>

> Capturas de la interfaz principal. Las pruebas de cámara se hicieron con el teléfono real y el módulo v4l2loopback activo.

## Novedades de la versión 1.1.0

Esta versión corrige los problemas detectados tras la 1.0.0:

* **Rotación de la interfaz y de la cámara:** la rotación automática del sistema estaba desactivada en el teléfono (la había bloqueado una prueba anterior); se restauró. Además se corrigió la fórmula de orientación de cámara (`sensorOrientation + rotación de pantalla`) y la vista previa, de modo que la interfaz pasa de una a dos columnas y la imagen de la cámara gira con el teléfono, también mientras está transmitiendo.
* **Cámara virtual arreglada en Discord y otras aplicaciones:** ffmpeg estaba descartando todos los fotogramas al escribir en v4l2loopback (`frame=0`, `drop=N`) porque la entrada H.264 por tubería se interpretaba a 25 fps y el sincronismo descartaba el resto. Ahora se fuerza `-framerate 30` en la entrada y `-fps_mode passthrough` en la salida. Además el sumidero v4l2 es un proceso persistente: al girar el teléfono o cambiar de lente solo se reinicia el decodificador y las apps que tienen la cámara abierta (Discord, OBS, navegador…) no pierden el dispositivo.
* **Dictado continuo en segundo plano, sin teclado:** ya no se abre la pantalla de dictado ni Gboard. Se usa el servicio de reconocimiento de voz de Google (el mismo motor que el dictado de Gboard) mediante `SpeechRecognizer`, sin `AccessibilityService`, sin permisos de superposición y sin ventana flotante. No hay parpadeo de ventanas en el dock, no hace falta desbloquear ni encender la pantalla y el dictado **solo termina cuando tú lo detienes** (atajo, botón «Detener dictado» o acción en la notificación). Tras cada frase o silencio se reanuda automáticamente; si falla la red reintenta con espera creciente.
* **Todo funciona con la pantalla apagada:** mientras hay cámara, micrófono o dictado activos se mantienen un `PARTIAL_WAKE_LOCK` y un `WifiLock` (se liberan solos al apagar los modos o desconectar). Verificado con el teléfono bloqueado y con `mWakefulness=Asleep`: el vídeo sigue a 30 fps, el micrófono sigue enviando audio y el dictado sigue reconociendo y escribiendo en el PC.
* **Rendimiento de la cámara:** decodificador y sumidero suman ~21 % de un núcleo con 720p30 (el sumidero v4l2 ~3 %); en reposo no queda ningún proceso ffmpeg.
* **Atajo:** el atajo por defecto es **Ctrl + Alt + M** (`Ctrl+Alt+D` estaba ocupado por otro componente del escritorio en el equipo de pruebas). El instalador migra configuraciones antiguas.

### Por qué parpadeaba el dock al dictar (corregido en 1.1.0)

En la 1.0.0 cada inicio de dictado lanzaba una actividad `DictationActivity` con `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TOP`, abría el teclado de Gboard y, al terminar, cerraba la actividad. Ese ciclo de crear y destruir una actividad y una ventana de teclado —repetido en cada sesión— provocaba la animación de abrir/cerrar ventana en el dock/recents. En la 1.1.0 se eliminaron `DictationActivity` y `GboardAccessibilityService`: el dictado vive en `LinkService` con `SpeechRecognizer` y **no crea ni cierra ninguna actividad, tarea, ventana ni teclado**. La única señal visible es la notificación permanente existente, que se actualiza en el sitio (mismo `id`, sin heads-up). En el PC, el dictado solo usa `wl-copy` (ayudante de portapapeles sin ventana) y el teclado virtual `/dev/uinput`; tampoco abre ventanas en el dock.

---

## Funciones

| Función | Qué hace |
|---|---|
| **Micrófono** | Envía el micro del teléfono a PipeWire/PulseAudio como fuente virtual **`PocketLink_Mic`** (48 kHz, mono, PCM s16le, paquetes de 20 ms). Cualquier app de videollamada, grabación o navegador la ve como un micrófono más. |
| **Cámara** | Codifica en el teléfono con **Camera2 + MediaCodec H.264 por hardware** y el PC lo publica en tiempo real como webcam **`/dev/video10`** («PocketLink Camera») con **v4l2loopback**. Vista previa, cámara frontal/trasera, 720p/480p y giro automático al rotar el teléfono. |
| **Dictado** | Pulsas **Ctrl + Alt + M** (o «Dictar ahora»), el teléfono escucha en segundo plano con el reconocimiento de voz de Google y lo que hablas se escribe en **la ventana que tengas enfocada** en el PC. Sin teclado, sin ventana, sin pausas: sigue hasta que lo detienes. |
| **Conexión directa** | **USB** con `adb reverse` y emparejamiento automático, o **Wi-Fi** con descubrimiento UDP y un código de 6 dígitos la primera vez. |
| **Pantalla apagada** | Micrófono, cámara y dictado siguen funcionando con la pantalla del teléfono apagada o bloqueada. |
| **Ligero y optimizado** | APK release de **0,43 MiB** (sin AndroidX ni Compose), sin procesos de vídeo en el PC cuando la cámara está apagada, backend asíncrono, cola acotada y descarte inteligente de fotogramas. |

---

## Capturas

| Teléfono · conectado | Teléfono · horizontal |
|---|---|
| <img src="docs/capturas/telefono-conectado.png" width="230"> | <img src="docs/capturas/telefono-horizontal.png" width="520"> |

La interfaz del teléfono se construye una sola vez; al girar pasa de una columna a dos columnas (cámara a la derecha) sin recrear actividades, de modo que la vista previa y el streaming sobreviven a la rotación.

---

## Arquitectura

```
┌────────────────────────────── Teléfono (Android 8+) ──────────────────────────────┐
│  MainActivity · interfaz adaptable (vistas nativas, sin AndroidX)                  │
│  LinkService (primer plano: connectedDevice + camera + microphone)                  │
│  LinkEngine ── WebSocket (JSON + tramas binarias) ── OkHttp                        │
│     ├── AudioStreamer     AudioRecord 48 kHz mono → 20 ms/PCM s16le                │
│     ├── CameraStreamer    Camera2 → MediaCodec H.264 (Surface) → NALs Annex-B      │
│     └── GoogleDictation   SpeechRecognizer (servicio de voz de Google) continuo    │
│  WakeLock parcial + WifiLock mientras hay algún modo activo                        │
│  Descubrimiento UDP 47801 (beacon del PC) · PairingReceiver (ADB)                  │
└────────────────────────────────────────────────────────────────────────────────────┘
                 ▲  USB: adb reverse tcp:47800 → 127.0.0.1:47800
                 │  Wi-Fi: ws://IP-del-PC:47800/ws (misma red local)
┌────────────────────────────── PC (Linux + GTK 4) ─────────────────────────────────┐
│  pocketlink gui (Libadwaita)  ──▶  PocketLinkBackend (asyncio + aiohttp)           │
│     ├── AudioSink: module-pipe-source vía libpulse (ctypes) → «PocketLink_Mic»     │
│     ├── VideoService: decodificador ffmpeg (H.264 → yuv420p 1280x720, rotación)    │
│     │                  → sumidero ffmpeg persistente (rawvideo → /dev/video10)     │
│     ├── DictationInjector: portapapeles (wl-copy/xclip) + teclado /dev/uinput     │
│     ├── AdbBridge: adb track-devices, reverse y emparejamiento automático          │
│     ├── DiscoveryBeacon: beacon UDP cada 2 s solo mientras no hay teléfono         │
│     └── HTTP de control local 127.0.0.1:47802 (CLI y atajo)                        │
└────────────────────────────────────────────────────────────────────────────────────┘
```

### Protocolo

* **Autenticación:** el PC guarda un token aleatorio de 256 bits en `~/.config/pocketlink/config.json` (permisos `600`). El teléfono lo recibe por USB (broadcast ADB `com.michaellozano.pocketlink.PAIR`) o lo obtiene al canjear el código de 6 dígitos de la sesión (`pair_required` → `pair` → `paired` + `auth_ok`). El código cambia en cada arranque del PC y hay 90 s para introducirlo, con límite de 5 intentos por conexión.
* **Control (texto JSON):** `hello`, `pair`, `auth_ok`, `status`, `audio_start/stop`, `video_start/stop`, `dictation_state/update/done/cancel`, `capabilities`, `cmd` (PC → teléfono) y `error`.
* **Medios (binario):**
  * Audio: `[0x01][seq u32 BE][PCM s16le]` — 20 ms = 1920 bytes.
  * Vídeo: `[0x02][flags u8][pts u32 BE][longitud u32 BE][H.264 Annex-B]` — `flags & 1` = keyframe; el codificador antepone SPS/PPS a los keyframes cuando hace falta. El PC espera un keyframe antes de alimentar un pipeline recién iniciado.
* **Puertos:** `47800/tcp` WebSocket (escucha en `0.0.0.0`), `47801/udp` descubrimiento, `47802/tcp` control local (solo `127.0.0.1`).

### Decisiones de diseño y rendimiento

* **Audio sin códecs:** PCM directo a un FIFO mediante `module-pipe-source`; cero CPU de codificación y latencia de milisegundos. El FIFO se limita a ~85 ms y se descarta audio viejo antes que acumular retraso.
* **Vídeo con hardware del teléfono:** Camera2 entrega directamente a la superficie del `MediaCodec`; el teléfono no toca píxeles. En el PC, un decodificador ffmpeg aplica rotación/escala/relleno y un segundo ffmpeg persistente escribe fotogramas completos de 1280×720 yuv420p en `/dev/video10`. Al girar el teléfono o cambiar de lente solo se reinicia el decodificador; el sumidero y su `/dev/video10` siguen abiertos. En saturación se descartan P-frames y se conserva el keyframe.
* **Corrección del vídeo mudo:** la entrada H.264 cruda por tubería se declara a 30 fps (`-framerate 30`) y la salida usa `-fps_mode passthrough`; sin esto ffmpeg interpretaba 25 fps y descartaba los fotogramas antes de escribirlos en v4l2loopback.
* **Dictado sin teclado:** `SpeechRecognizer` con `EXTRA_PARTIAL_RESULTS` y `EXTRA_LANGUAGE=es-ES`; los parciales se agrupan ~85 ms en el PC y se envían solo los cambios (pegado + retrocesos) a la ventana activa. El portapapeles se restaura al terminar. Si el micrófono del PC estaba transmitiendo, se pausa durante el dictado y se reanuda al pararlo.
* **Bajo consumo en reposo:** sin teléfono conectado solo se emite un beacon UDP cada 2 s; con el teléfono conectado no se emite beacon. La GUI no tiene animaciones en reposo. `adb track-devices` evita sondeos periódicos. En el teléfono no se retiene ningún WakeLock/WifiLock si no hay cámara, micrófono ni dictado activos.
* **Inserción de texto sin root ni diálogos del portal:** `/dev/uinput` (con ACL de la sesión) crea un teclado virtual; el texto se pega con Ctrl+V usando el portapapeles, que se restaura al terminar. Si prefieres terminales, `paste_shortcut` admite `"ctrl+shift+v"`.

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

**Teléfono:** Android 8.0 o superior (probado en Infinix X669, Android 12) con los Servicios de Google / app Google (para el reconocimiento de voz). No necesita Gboard como teclado abierto ni servicios de accesibilidad.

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
# Descarga pocketlink-1.1.0.apk desde la pestaña Releases de este repositorio y luego:
ANDROID_SERIAL=<serial> scripts/install-android.sh ruta/a/pocketlink-1.1.0.apk
```

Opción B — compilar desde el código (JDK 17, Android SDK 35):

```bash
cd android
./gradlew assembleRelease     # usa android/key.properties si existe; si no, firma de depuración
cd ..
ANDROID_SERIAL=<serial> scripts/install-android.sh
```

`install-android.sh` instala el APK, concede micrófono, cámara y notificaciones y abre la app. Si hay un solo dispositivo conectado no hace falta indicar `ANDROID_SERIAL`. En un teléfono nuevo también puedes hacerlo a mano desde la app con el botón **Permisos**.

### 3. Cámara virtual (una sola vez, con sudo)

```bash
sudo bash ~/.local/share/pocketlink/scripts/setup-system.sh
```

O desde la app: tarjeta **Cámara → Configurar → Instalar ahora** (pide la contraseña con `pkexec`; también puedes copiar el comando).

El script instala `v4l2loopback-dkms`, configura `/etc/modprobe.d/pocketlink-v4l2loopback.conf` con `video_nr=10`, `card_label="PocketLink Camera"` y `exclusive_caps=1`, añade reglas udev para `uinput` y la cámara, y carga el módulo. Tras ello, en **Estado del sistema → Reintentar** la cámara aparece como `/dev/video10` y cualquier aplicación (Discord, Zoom, Meet, OBS, navegador…) puede seleccionarla como webcam.

> Si Secure Boot está activo y el módulo DKMS no está firmado, la carga puede fallar; el script lo indica. Si ya tenías `v4l2loopback` cargado con otras opciones y estaba en uso, reinicia la sesión para aplicar la etiqueta.

### Rotación automática

La app no bloquea la orientación: respeta la rotación automática de Android. Si tu teléfono no gira, activa **Rotación automática** en el panel rápido (en el equipo de pruebas había quedado desactivada y se restauró). Con ella activa, la interfaz cambia entre vertical y horizontal y la cámara actualiza su orientación en la vista previa, en el flujo hacia el PC y en las aplicaciones que usan la webcam.

---

## Uso

### Conectar

1. Abre PocketLink en el PC y en el teléfono (con el PC abierto, el teléfono se conecta solo).
2. **USB:** activa *Depuración USB* y conecta el cable. Mientras el PC está abierto, `AdbBridge` detecta el dispositivo, ejecuta `adb reverse tcp:47800 tcp:47800` y envía la configuración al instante. La píldora del teléfono muestra **Conectado · USB**.
3. **Wi-Fi:** ambos en la misma red local. El PC emite un beacon UDP; el teléfono lo escucha y, la primera vez, pide el **código de 6 dígitos** que aparece en la tarjeta superior del PC. Al canjearlo guarda el token y las siguientes veces se conecta solo. Si hay cable USB y Wi-Fi a la vez, el PC pasa automáticamente a USB.

### Micrófono y cámara

Activa los interruptores en el teléfono o en el PC; ambos lados se mantienen sincronizados. Puedes usar los dos a la vez e incluso con la pantalla apagada.

* En el PC, la fuente de entrada es **`PocketLink Micrófono`** (`PocketLink_Mic`) y la cámara es **`PocketLink Camera`** (`/dev/video10`, 1280×720 a 30 fps).
* En el teléfono puedes alternar **Trasera / Delantera** y **720p / 480p**. El vídeo se envía siempre en orientación corregida según cómo sostengas el teléfono: en horizontal llena 16:9; en vertical se muestra centrado con barras laterales para no deformar.
* Al girar el teléfono o cambiar de lente, el decodificador se reinicia en ~1 s pero `/dev/video10` permanece abierto: Discord u otra app no pierden la cámara.
* Con la pantalla apagada la app mantiene la sesión de cámara del sistema y el sumidero sigue recibiendo fotogramas; al volver a encender, la vista previa se reengancha.

### Dictado

1. Coloca el cursor en cualquier campo de texto del PC (navegador, editor, chat…).
2. Pulsa **Ctrl + Alt + M**, el botón **Dictar ahora** o la acción de notificación. **No se abre ningún teclado ni ventana**: el teléfono empieza a escuchar en segundo plano (puedes apagar la pantalla).
3. Habla con naturalidad. El reconocimiento de voz de Google envía parciales y resultados; el PC los escribe en la ventana activa, corrigiendo con retrocesos cuando el texto se revisa. Al terminar una frase o guardar silencio, la escucha continúa automáticamente.
4. El dictado **solo se detiene cuando tú lo decides**: vuelve a pulsar **Ctrl + Alt + M**, pulsa **Detener dictado** en la app o usa **Detener dictado** en la notificación. El texto final se confirma, se restaura el portapapeles y, si el micrófono estaba transmitiendo, se reanuda.

Si el micrófono del PC estaba activo, se pausa mientras dictas para no competir por el micrófono físico del teléfono. El idioma por defecto es español (`es-ES`). El dictado usa la red para el servicio de voz de Google; si se cae la conexión, la sesión sigue activa y reintenta.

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

Variables útiles: `POCKETLINK_NO_ADB=1` (desactiva el puente USB), `POCKETLINK_NO_DISCOVERY=1`, `POCKETLINK_NO_SHORTCUT=1`, `POCKETLINK_VIDEO_SINK=/ruta.jpg` (sumidero de pruebas), `POCKETLINK_DUMP_H264=/ruta.h264` (depuración del flujo de vídeo), `POCKETLINK_GUI_APP_ID` (pruebas aisladas). El atajo se cambia editando `shortcut_binding` en `config.json` y ejecutando `pocketlink setup-shortcut` (o desde Ajustes de teclado de GNOME).

---

## Rendimiento medido

Mediciones reales en el equipo de desarrollo (HP Victus, Ubuntu 26.04, Infinix X669 Android 12; Wi-Fi 5 GHz y USB):

| Escenario | Resultado |
|---|---|
| APK release firmado (1.1.0) | **453 780 bytes (0,43 MiB)** |
| App de escritorio (GUI + backend) en reposo, conectada por USB | **PSS ~79 MB** (RSS ~169 MB, en su mayoría bibliotecas GTK compartidas), **0,0 % de CPU** en 10 s sin modos activos |
| Backend sin GUI (`pocketlink daemon`) | ~47 MB RSS |
| Cámara virtual activa (720p30) | decodificador ~18,5 % + sumidero v4l2 ~2,9 % de un núcleo; **29,8–30 fps, 0 fotogramas descartados** |
| Captura desde `/dev/video10` (prueba con ffmpeg, 2 s) | **60 fotogramas a 30/1 fps**, 1280×720 YU12 |
| Teléfono en reposo / transmitiendo | PSS ~58 MB / ~53 MB |
| Pantalla apagada (`mWakefulness=Asleep`) | cámara 27,9–30 fps, 60 fotogramas capturados en 2 s; micrófono 601 paquetes; dictado reconociendo y enviando texto |
| Rotación con la cámara activa | el sumidero conserva el mismo PID y `/dev/video10`; el lector recibe fotogramas antes y después del giro |

En reposo el consumo de CPU es prácticamente nulo; en el teléfono no queda ningún WakeLock retenido cuando todos los modos están apagados.

---

## Pruebas

```bash
cd desktop
PYTHONPATH=. python3 -m unittest discover -s tests -v
# 18 pruebas: protocolo, inyección de texto con diferencias/retrocesos/cancelación,
# filtros de rotación, backend completo (emparejamiento, audio, vídeo, capacidades,
# comandos, dictado con agrupación de parciales, código de vinculación) -> OK
```

Además se verificó en vivo con el teléfono y el PC reales:

* **Conexión:** USB automática (reverse + broadcast) y Wi-Fi (beacon + token + código), emparejamiento con código incorrecto y correcto.
* **Micrófono:** captura posterior con `pw-record` desde `PocketLink_Mic`; sigue transmitiendo con la pantalla apagada.
* **Cámara:** 720p30 (29,8–30 fps, 0 descartes) con el teléfono real; captura continua desde `/dev/video10` incluso con la pantalla apagada; dos clientes (ffmpeg y Discord) abiertos a la vez sobre el dispositivo; rotación en caliente con el mismo sumidero; frontal/trasera; 720p/480p.
* **Discord:** se comprobó que el fallo era que ffmpeg escribía cero fotogramas en `/dev/video10`. Con el arreglo, el lector de prueba recibe 30 fps y Discord mantiene `/dev/video10` abierto junto al sumidero mientras la cámara está activa.
* **Dictado:** inicio desde el PC y desde el teléfono, sin abrir actividad ni teclado; servicio de voz de Google reconociendo voz real en español; Pantalla apagada y bloqueada (`Asleep`) con el dictado activo y texto llegando al PC; parada explícita desde el atajo y desde la CLI; el micrófono se suspende y se reanuda.
* **Pantalla apagada:** cámara y micrófono iniciados y detenidos desde el PC con el teléfono bloqueado y la pantalla apagada.
* **GUI:** interruptores, botón de dictado y diagnóstico accionados con clics reales sobre la ventana.

---

## Skills de skills.sh utilizados

Se instalaron con `npx skills add` y quedaron registrados en `skills-lock.json` (y en `.agents/skills/`):

| Skill | Origen | Instalaciones | Commit | Aplicación en PocketLink |
|---|---|---|---|---|
| `frontend-design` | `anthropics/skills` | 1,3 M | `719bc4d` | Dirección visual propia: papel cálido + tinta + cobalto/coral, tipografías Bricolage Grotesque y Archivo, ilustración del enlace; se evitó el cliché de fondo casi negro con verde ácido. |
| `web-design-guidelines` | `vercel-labs/agent-skills` | 1 M | `18e8440` | Contraste, foco visible, etiquetas accesibles en interruptores y botones, estados de error/éxito, áreas táctiles de 48 dp, textos de ayuda claros. |
| `performance-optimization` | `addyosmani/agent-skills` | 99,1 K | `702dac3` | Medir antes/después, evitar trabajo innecesario (vistas nativas, sin AndroidX, APK 0,43 MiB), colas acotadas y descarte de fotogramas, GPU/hardware en el teléfono, animaciones solo cuando aportan estado, presupuesto de CPU en reposo. |
| `mobile-app-ui-design` | `ceorkm/mobile-app-ui-design` | 16,2 K | `0ad61f0` | Jerarquía tipográfica de 2 familias, regla 60/30/10, rejilla de 4/8 pt, CTA en zona de pulgar, tarjetas por módulo con color funcional, estados de conexión/permiso/cámara no disponible. |

---

## Estructura del repositorio

```
pocketlink/
├── android/                         App Android (Kotlin, Gradle 8.9, AGP 8.7.3, SDK 35)
│   └── app/src/main/java/com/michaellozano/pocketlink/
│       ├── MainActivity.kt          Tablero adaptable
│       ├── LinkEngine.kt            Conexión, descubrimiento, medios, dictado y bloqueos
│       ├── AudioStreamer.kt         AudioRecord → PCM 20 ms
│       ├── CameraStreamer.kt        Camera2 + MediaCodec H.264
│       ├── GoogleDictation.kt       Reconocimiento continuo en segundo plano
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

* **La app no gira:** activa **Rotación automática** en Android. La app no fuerza ninguna orientación; en este equipo la rotación automática estaba desactivada y se volvió a activar.
* **La cámara no aparece en Discord u otra app:** comprueba `lsmod | grep v4l2loopback`, `v4l2-ctl --list-devices` y que `PocketLink Camera` aparezca en `/dev/video10`. Pulsa **Reintentar** en Estado del sistema. Si una app abrió la cámara antes de que el teléfono empezara a emitir, desactiva y activa la cámara una vez. Con la versión 1.1.0 el flujo entrega 30 fps reales; puedes comprobarlo con `ffmpeg -f v4l2 -i /dev/video10 -t 2 -f null -` (debe mostrar ~60 fotogramas).
* **El dictado no escribe:** verifica el permiso de micrófono de PocketLink y que el teléfono tenga red (el reconocimiento de Google es online) y el servicio de voz de Google activo. En *Ajustes → Aplicaciones → PocketLink → Permisos* debe estar el micrófono; no se necesita accesibilidad ni superposición.
* **El dictado se detuvo:** solo debería ocurrir si pulsaste el atajo, «Detener dictado» o la notificación, o si se agotó el permiso de micrófono. Ante silencios, errores de red o frases nuevas se reinicia solo.
* **El dictado no escribe en una terminal:** algunas terminales usan Ctrl+Shift+V; pon `"paste_shortcut": "ctrl+shift+v"` en `config.json` y reinicia PocketLink. Los campos de contraseña suelen bloquear el pegado por diseño.
* **El atajo no responde:** comprueba `gsettings get org.gnome.settings-daemon.plugins.media-keys custom-keybindings` y que `~/.local/bin/pocketlink dictate toggle` funcione en una terminal. En escritorios que no sean GNOME, asigna ese comando manualmente a una tecla.
* **`/dev/uinput` sin permisos:** el script de sistema instala la regla udev; si no, añade tu usuario al grupo `input` o vuelve a iniciar sesión.
* **El teléfono no se conecta por Wi-Fi:** deben estar en la misma subred (sin aislamiento de clientes). El puerto UDP 47801 debe permitir broadcast. Si el código caducó, reinicia la app del PC (el código cambia en cada arranque); el token ya emparejado sigue siendo válido.

---

## Privacidad y seguridad

* Todo ocurre en tu red local; no hay servidores propios, cuentas ni telemetría. El dictado envía audio al servicio de reconocimiento de voz de Google del teléfono, igual que haría Gboard.
* El WebSocket exige el token de 256 bits; un dispositivo nuevo necesita el código de 6 dígitos que se muestra solo en el PC y que cambia al reiniciar. Hay límite de 5 intentos por conexión y se puede rotar el código desde la CLI o la GUI.
* La app ya no solicita permisos de accesibilidad, superposición ni pantalla completa.
* El puerto de control (`47802`) escucha solo en `127.0.0.1`.
* El portapapeles se restaura al terminar cada dictado.

## Licencia

Código bajo licencia [MIT](LICENSE). Tipografías **Bricolage Grotesque** y **Archivo** bajo SIL Open Font License 1.1 (incluidas en `desktop/pocketlink/assets/fonts/` y `android/app/src/main/res/font/`). Las skills de terceros conservan sus licencias y autores originales.
