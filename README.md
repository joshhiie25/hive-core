# hive-core

Backend de Hive para Android: lanza cada emulador (cell) en su propio proceso `:emu`, le da video y audio y le pasa el mando.

## Estado (hito 1)

- `GameActivity` corre en el proceso `:emu`, carga la cell por el puente JNI (`app/src/main/cpp/hive_bridge.c`, el lado host de `hive-abi`), dibuja en un `SurfaceView` y reproduce el audio con AAudio, que marca el ritmo de la emulación.
- `LauncherActivity` es un selector de ROM temporal. Cuando exista Comb, abrirá la ROM y pedirá a Hive por AIDL.
- Probado en un AYN Thor (Android 13): la ROM sintética de la prueba de humo de `hive-cells` se ve en pantalla y corre a unos 60 fps.
- Sin probar: ROM real, sonido audible, mando físico, GB/GBC.
- `HiveService` (AIDL) expone el catálogo (`Catalog.kt`, fijo por ahora) a Comb, protegido con el permiso `com.hive.permission.CLIENT` (`signature`). Comb lanza `GameActivity` directamente.
- Aún no hay: actualizar/rollback por AIDL, gestor de cells (por ahora la cell va dentro del APK como `jniLibs`), rollback, estados de guardado en la interfaz.

## Compilar

1. `gradlew assembleDebug` (JDK 17 o superior, `ANDROID_HOME` apuntando al SDK, NDK 28.2).
2. Instalar `app/build/outputs/apk/debug/app-debug.apk` y publicar cells con `hive-cells/tools/publish.py` (el build debug busca el servidor en `http://127.0.0.1:8765/`, vía `adb reverse`; el de release no tiene servidor aún).
3. `gradlew testDebugUnitTest`: 15 tests JVM (`CellStore` y `Trust`).

`android.overridePathCheck=true` está activado porque la carpeta del proyecto tiene una "ó" y el plugin de Android lo rechaza por defecto. Aun así el compilador AIDL falla con esa ruta: compila desde un enlace ASCII (ver `comb-app/README.md`, punto 3).

## Lanzar una ROM sin el selector (solo debug)

El manifest de debug quita el permiso de firma de `GameActivity` para poder lanzarla desde adb; el de release lo exige.

**Servidor y clave por tipo de build** (`app/build.gradle.kts`): debug usa `http://127.0.0.1:8765/` y la clave de desarrollo; release usa `https://joshhiie25.github.io/hive-cells/` (GitHub Pages, que publica el CI de hive-cells) y la clave de producción. `Trust.ROOT_KEY` lee `BuildConfig.ROOT_KEY`.

```
adb push rom.gba /data/local/tmp/rom.gba
adb shell "run-as com.hive.core sh -c 'mkdir -p files/roms && cp /data/local/tmp/rom.gba files/roms/'"
adb shell am start -n com.hive.core/.GameActivity -d file:///data/data/com.hive.core/files/roms/rom.gba
```

## Gestor de cells

- `CellStore`: carpeta por versión (nunca se modifica), `state` con el historial de activaciones y las versiones rechazadas. La versión activa es la última del historial, así que volver atrás es quitarla. Conserva las 3 últimas versiones.
- `Updater` + `Trust`: descarga `index.json` y `.sig`, verifica la firma ed25519 (BouncyCastle: `java.security` no trae Ed25519 antes de Android 14, comprobado en Android 13), y luego manifest y librería por hash y tamaño, en streaming y con tope de tamaño. Nada llega a la ubicación viva sin pasar toda la cadena; los fallos devuelven un código (`ERR_SIGNATURE`, `ERR_INTEGRITY`...) y no cambian nada. Solo habla con el servidor configurado.
- Cambiar de versión: `activateVersion` activa otra versión ya instalada sin rechazar ni borrar nada (la que se deja sigue instalada). `installCell(id, versión)` descarga y activa una versión concreta del índice, también una rechazada (se le quita la marca). Hive guarda las 3 últimas versiones activadas; al pasar de ahí se borra la más antigua. `CellInfo.availableVersions` lista todo lo que ofrece el índice.
- Rollback manual: `rollbackCell` marca la versión activa como rechazada y vuelve a la anterior buena; no se vuelve a ofrecer.
- Rollback automático: `GameActivity` escribe un marcador `launching` antes de arrancar la cell y lo borra a los 3 s o al terminar sin caerse. Si el siguiente arranque lo encuentra, esa versión se cayó: se rechaza y se usa la anterior (con aviso).
- Índice viejo: Hive guarda en `filesDir/cache/index.seen` el `generated_at` más nuevo que aceptó y rechaza (`ERR_STALE`) un índice firmado pero más antiguo, para que un servidor no pueda reenviar uno viejo que aún ofrece una versión ya revertida. El mismo índice otra vez sí vale. Límites: una instalación nueva o con datos borrados no tiene historial, y no hay caducidad, así que un servidor que simplemente deja de actualizar no se detecta.
- Al cerrar cada juego el puente hace `dlclose`: el proceso `:emu` sobrevive y el siguiente juego podría usar otra versión de la cell.

Probado en un AYN Thor (Android 13): instalar, actualizar, volver atrás, caída de la cell con `SIGSEGV` y reversión automática, librería con un byte alterado, e índice modificado sin firma (los dos últimos se rechazan sin tocar lo instalado).

Límites conocidos: una caída después de los 3 s no se atribuye a la cell; sin bloqueo entre procesos para el estado (escrituras atómicas); la caché del índice se re-verifica al leer; sin progreso de descarga (el AIDL bloquea).

## Elegir cell al lanzar

`GameActivity` acepta el extra opcional `com.hive.extra.CELL` (id de cell). Con `adb`: `am start -n com.hive.core/.GameActivity -d file:///sdcard/.../juego.gba --es com.hive.extra.CELL gba_emu`. Un id desconocido o que no sirve el sistema se ignora y se usa el valor por defecto (`Catalog.cellFor`).

## Icono

`app/src/main/res` trae el icono adaptativo de `images/Hive/Android/res` (con variante monocromática desde Android 13). En release Hive **no tiene entrada en el lanzador**: el usuario solo ve Comb, y Hive sigue accesible desde Ajustes → Apps y por AIDL. El build debug añade de vuelta el icono (`app/src/debug/AndroidManifest.xml`) para abrir el selector de ROM a mano.

## Id de juego

`GameId.kt`: el id es el SHA-1 del ROM (se calcula en el hilo del emulador, sobre un `dup` del descriptor y por posición, así que la cell recibe el descriptor intacto). Los guardados van en `filesDir/saves/<sistema>/<sha1>/`. Si existe una carpeta antigua con el nombre de archivo (versiones anteriores), se mueve una vez a la del hash; si la del hash ya existe no se toca ni se mezcla. Dos ROMs con el mismo contenido comparten guardado. Tests: `GameIdTest`. Probado en el Thor con Megaman Zero 1: la carpeta por nombre pasó a la del hash con el guardado intacto.

## ROMs en zip

`GameActivity` acepta un `.zip`: copia a `cacheDir` la primera entrada que algún sistema reconozca por extensión, la abre y borra la copia al instante (el descriptor sigue valiendo). Se descomprime en el hilo de UI (shortcut: vale para zips de ROM pequeños; con varias ROMs dentro juega la primera). El id del juego es el hash de la ROM descomprimida, igual que si estuviera suelta. Probado en el Thor con Super Mario Bros (E).zip.

## Cells que dibujan por su cuenta (modo superficie)

Una cell con `video_mode = HIVE_VIDEO_SURFACE` (la de N64 lo necesitará, con OpenGL ES) no recibe fotogramas: el puente nunca toca la ventana y se la entrega con `set_surface()`. Siempre se llama desde el hilo del emulador, al principio de cada vuelta del bucle, con `window_lock` tomado para que el hilo de UI no libere la `ANativeWindow` en mitad de la llamada. Al destruirse la `Surface`, `nSetSurface(null)` espera (hasta 1 s) a que la cell haya recibido `HIVE_SURFACE_NONE`, para que deje de dibujar antes de que la ventana desaparezca. Una cell nueva recibe la superficie existente tras `load()`.

Solo en builds debug, `GameActivity` acepta `--es com.hive.extra.LIB <ruta>` (una librería dentro de `filesDir`) para probar una cell sin publicarla ni instalarla:

```
adb push libhive_surface.so /data/local/tmp/
adb shell run-as com.hive.core mkdir -p files/dev
adb shell run-as com.hive.core cp /data/local/tmp/libhive_surface.so files/dev/
adb shell am start -n com.hive.core/.GameActivity -d file:///sdcard/Download/x.nes --es com.hive.extra.LIB /data/user/0/com.hive.core/files/dev/libhive_surface.so
```

El sistema sale de la extensión del archivo (cualquier ROM reconocida sirve). Probado en el Thor con `hive-cells/tests/surface_cell`: EGL + GLES2 sobre la ventana, 60 fps con el audio como reloj, y pérdida de superficie (Home) sin caída. Sin probar: cambios de tamaño de la superficie y que el botón A llegue a una cell en modo superficie (el mismo camino de entrada ya funciona con las demás).

## Opciones por cell

`Options.kt` guarda los valores en `filesDir/options/<cellId>.properties` y rechaza cualquier clave o valor que el manifest de la cell no declare (`OptionsTest`). `GameActivity` envía a la cell, con `nSetOption`, los valores de las opciones que aplican al sistema del juego, después de `nLoad` y antes del primer cuadro. `HiveService` expone `getCellOptions`/`setCellOption` (AIDL v4). Shortcut: los valores son por cell (no por sistema ni por juego) y se aplican al abrir el siguiente juego, no en caliente.

## Controles táctiles y menú en juego

`TouchControls.kt` dibuja sobre el juego un d-pad (un stick analógico en N64), los botones del sistema (GB/GBC/NES: A B; GBA: + L R; SNES: A B X Y L R; N64: A B Z L R, cuatro botones C y Start) y un botón de menú que siempre está. Varios dedos a la vez. Se muestran por defecto solo si no hay un mando físico (`SOURCE_GAMEPAD`); el menú puede forzarlos u ocultarlos (se guarda en las preferencias `hive_ui`). Los botones C de N64 viajan como X, Y, SELECT y L3 (`Pad.L3` nuevo), y el stick izquierdo (táctil o físico) llega a la cell como eje; en los demás sistemas el stick físico sigue siendo el d-pad.

El menú (botón ≡ o Atrás) pausa el juego (`nSetPaused`: el bucle no avanza cuadros) y ofrece guardar y cargar estado en 3 ranuras (`state-<cell>-<ranura>.sav` en la carpeta de guardados del juego: los estados no se comparten entre cells), alternar los controles y salir. El estado lo ejecuta el hilo del emulador (`nStateRequest`/`nStateResult`, la UI sondea); los resultados salen como aviso. Probado en el Thor: estados en mGBA (Megaman Zero 1) y Mupen64Plus (Mario Kart 64, volviendo de otra escena), Start táctil en GBA y los botones de N64 dibujados. Shortcut: layouts fijos (no se pueden mover ni redimensionar), sin vibración; el menú es un `AlertDialog` básico; una cell que no soporte estados devuelve `UNSUPPORTED`.

## Nintendo DS y toque

- **Sistema `nds`:** `.nds`, con la cell `melonds`. La proporción sale del `av_info` de la cell (`Native.nAspect`) tras aplicar las opciones, no de una lista fija; así la disposición lado a lado también encaja.
- **Overlay DS:** cruceta, A/B/X/Y en rombo, L, R, Start y Select.
- **Pantalla táctil:** un toque sobre la imagen que no cae en un control se envía a la cell con `Native.nSetPointer` (coordenadas 0..32767 sobre la imagen). Funciona aunque los controles táctiles estén ocultos por haber un mando físico.
- **Sin probar:** disposición lado a lado en el dispositivo y arrastres largos con el lápiz.

## Mega Drive, Master System y Game Gear

`GameActivity` reconoce `.md .gen .smd` como sistema `genesis` (4:3). El overlay dibuja A, B y C en arco (Hive Y, B y A: la cell los asigna a los botones A, B y C de la consola) más Start y Select (que la cell usa como Mode). Shortcut: sin X, Y y Z del mando de 6 botones en pantalla. `.sms` y `.gg` van como `mastersystem` (4:3) y `gamegear` (10:9), con los botones 1 y 2 (Hive B y A) y Start; no dibujan Select.

## PlayStation
`GameActivity` reconoce `.cue`, `.chd`, `.pbp` y `.m3u` como `psx` (no `.bin` ni `.iso`: demasiado ambiguos) y ahora pasa a la cell la **ruta** del archivo cuando viene de un `file:` URI (`Native.nLoad(fd, name, path)` → `hive_content.path`), porque un `.cue` nombra sus pistas por ruta relativa. Una entrada de un `.zip` sigue entrando solo por descriptor. El menú en juego añade **Cambiar de disco** cuando la cell define `next_disc` (una cell de PlayStation con un `.m3u`); la petición usa el mismo buzón que los estados y avisa "Disco N de M". Hive crea `saves/<sistema>/shared/` y se lo pasa a la cell como `shared_dir` (la memory card de PS1 vive ahí). Overlay táctil `psx`: ✕○□△, L1/R1, L2/R2, Start y Select, sin sticks.

## Arcade

Un .zip en una carpeta llamada 
eogeo o rcade no se descomprime: es el juego (un set de ROMs) y se entrega entero a la cell, con su ruta. El sistema sale del nombre de la carpeta, no de la extensión. Overlay de 4 botones con COIN y aspecto 4:3.

`GameActivity` reconoce `.gdi` y `.cdi` como sistema `dreamcast` (4:3, con stick analógico). El overlay dibuja A, B, X, Y y Start, y L/R actúan como los gatillos analógicos; las letras van por posición, así que Hive B (abajo) es el A de la Dreamcast. Probado en el Thor con Crazy Taxi (Flycast 2.7.0+hive.2).

`GameActivity` reconoce `.scummvm` como sistema `scummvm` (4:3). Un toque sobre la imagen llega a la cell con `set_pointer` (el overlay solo dibuja L, R, ESC y MENU). Al soltar, Hive manda `x=0, y=0`: una cell debe conservar la última posición para el clic. Probado con ScummVM 2026.4.0 en el Thor.

### Games that are a file with neighbours (`easyrpg`, `scummvm`, `psx`, `dreamcast`)

Comb launches a document picked on shared storage (a `content://com.android.externalstorage.documents/...` URI), which only gives a descriptor. For these systems `GameActivity.storagePath` turns the document id (`<volume>:<path>`) into the real path (`/storage/<volume>/<path>`, `primary` is `/storage/emulated/0`) and passes it as `hive_content.path`, so the cell can read the folder or the tracks next to the file. Other systems keep using the descriptor. Needs the app to be able to read that storage; if the path is not readable the cell gets `path == NULL`.

## El contrato (`abi/`)

La cabecera C (`abi/include/hive_abi.h`), la AIDL entre Comb y Hive (`abi/aidl`) y los esquemas JSON del manifiesto y del índice (`abi/manifest`) viven aquí; antes eran el repositorio `hive-abi`. Comb y `hive-cells` los leen de esta carpeta (deben ser repositorios hermanos de `hive-core`). Esos archivos son MIT (`abi/LICENSE`) aunque el resto del repositorio sea GPL. Comprobación: `python abi/tests/check.py`.

## Núcleos de libretro

Desde diciembre de 2026 Hive también carga núcleos de libretro, además de las cells propias. Al abrir la librería, si no exporta `hive_cell_entry` pero sí `retro_run`, `app/src/main/cpp/libretro_host.c` la presenta como una cell (`hive_cell_api`), así que el resto de Hive no distingue la diferencia: mismo bucle, mismos estados, mismos guardados de batería (`battery.sav`) y mismo mando.

- **Qué cubre hoy:** núcleos con dibujo por software (formatos 0RGB1555, RGB565 y XRGB8888), opciones por la forma antigua `SET_VARIABLES`, mando, analógico y puntero, estados, guardado de batería y cambio de disco.
- **Qué no:** los núcleos que piden GL/Vulkan (`SET_HW_RENDER`) y las opciones v1/v2 de núcleo; el entorno responde que no las ofrece.
- **Probado:** el núcleo de mGBA 0.10.5 en el Thor, a 60 fps con audio, vídeo y mando. Los estados y el guardado de batería al salir no están probados todavía.
- **Cómo se publica:** como cualquier cell, en `hive-cells`, con `"kind": "libretro"` en el manifiesto.
- **Crédito:** `libretro.h` es del proyecto libretro (licencia MIT, texto en la propia cabecera).

## Licencia

GPL-3.0-or-later (`LICENSE`) con un permiso adicional (`LICENSE-EXCEPTION.md`): Hive puede ejecutar cualquier cell, tenga la licencia que tenga (GPL-2.0-only, no comercial…), porque las cells son librerías aparte que se descargan en tiempo de ejecución y no van dentro de Hive. Cada cell sigue su propia licencia: ver `THIRD-PARTY.md` en `hive-cells`.
