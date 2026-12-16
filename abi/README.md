# abi (el contrato de Hive)

Esta carpeta era el repositorio `hive-abi` y ahora vive dentro de `hive-core`; Comb y `hive-cells` la leen desde aquí (carpeta hermana `hive-core`). Los archivos son MIT (`LICENSE` de esta carpeta), aunque el resto de `hive-core` sea GPL.

Contrato entre Comb (frontend), Hive (backend) y las cells (módulos de emulador).
Es el primer entregable del proyecto: todo lo demás depende de él.

## Contenido (borrador v1)

- `include/hive_abi.h`: cabecera C. Un solo símbolo exportado, `hive_cell_entry()`, que devuelve la tabla `hive_cell_api`. Video por software o por superficie, audio estéreo int16, mando genérico, estados por ruta, ROM por descriptor de archivo.
- `aidl/com/hive/abi/`: interfaz AIDL Comb -> Hive (`IHiveService` v5: catálogo, `checkUpdates`, `installCell` (una versión concreta o la estable), `activateVersion` (cambiar a otra ya instalada, sin rechazar nada), `rollbackCell`, opciones por cell, con códigos de resultado; parcelables `CellInfo` y `SystemInfo`). Ver "Lanzar un juego" abajo.
- `manifest/`: esquemas JSON del manifest de cada cell y del `index.json`. Solo `index.json` se firma (`index.json.sig`, ed25519); el índice fija el hash de cada manifest y cada manifest el de su librería.
- `examples/`: manifest e índice de ejemplo, con hashes de relleno.
- `tests/check.py`: valida ejemplos contra los esquemas, referencias cruzadas, que la cabecera parsea y que el orden de `hive_cell_api` no cambia sin subir la versión.

```powershell
pip install -r tests/requirements.txt
python tests/check.py
```

No comprobado: los `.aidl` (hace falta el compilador de Android) ni una compilación real de la cabecera en C. El paquete `com.hive.abi` es provisional hasta fijar el `applicationId`.

## Varias cells por sistema

Un sistema puede tener varias cells (por ejemplo GBA con una cell multiplataforma y otra nativa y ligera para Android). El contrato ya lo permite:

- Una cell declara en su manifest los sistemas que atiende; varias cells pueden declarar el mismo. Los `id` de cell son únicos.
- `default_cell` del índice es solo el valor por defecto. Comb guarda la preferencia del usuario (por sistema o por juego) y la envía al lanzar el juego como extra `com.hive.extra.CELL` de `GameActivity`. Si esa cell no está instalada o no sirve el sistema, Hive usa el `default_cell` y, si tampoco, cualquier cell que lo sirva. Para saber qué cells sirven un sistema, Comb cruza `listCells()` con `CellInfo.systems`.
- Save states: nunca se comparten entre cells, porque cada emulador usa su formato. Van en `states/<sistema>/<gameId>/<cellId>/`.
- Guardados de batería (SRAM): viven en `saves/<sistema>/<gameId>/`, con `gameId` = SHA-1 del ROM en hexadecimal (el que listan No-Intro, así que renombrar el archivo no pierde el guardado) y se comparten entre las cells del mismo sistema. Suelen ser compatibles, pero no está garantizado: pendiente decidir si el manifest declara un formato de guardado para saber cuándo es seguro compartirlos.

## Lanzar un juego

Android no deja que un servicio en segundo plano abra una Activity, así que el AIDL no tiene `launch()`: Comb inicia directamente la `GameActivity` de Hive con un `Intent` cuyo `data` es el URI de la ROM (SAF) y la bandera `FLAG_GRANT_READ_URI_PERMISSION`. La `GameActivity` y el servicio exigen el permiso `com.hive.permission.CLIENT` (nivel `signature`): solo apps firmadas con la misma clave. Actualizar e instalar sí van por AIDL (bloqueantes); los eventos de progreso y de sesión llegarán con un `IHiveCallback` cuando la interfaz los necesite.

## Opciones por cell

Cada cell declara sus ajustes en `cell.json` (campo `options` del manifest firmado): `key`, `name`, `description`, `type` (`bool`, `choice` o `int`), `default` (siempre texto; bool = "0"/"1"), `choices` (valor y etiqueta), `min`/`max` y `systems` opcional. Hive guarda un valor por cell y por opción, lo valida contra el manifest y lo entrega a la cell con `set_option(key, value)` tras `load()` y antes del primer `run_frame()`; `HIVE_ERR_UNSUPPORTED` significa que la cell lo ignora. El AIDL (v4) lo expone con `getCellOptions(id)` (JSON con las opciones y su valor actual) y `setCellOption(id, key, value)`; Comb dibuja la pantalla de ajustes a partir de ese JSON, sin código por cell.

## Arquitectura

```
Comb (frontend) --AIDL--> Hive (backend) --> un proceso por cell (:emu_mgba, ...)
                              |
                              +--> cells/<id>/<versión>/ + current   (rollback = mover current)
hive-cells (CI) --> servidor con index.json firmado --> Hive descarga y verifica
```

Jerarquía del catálogo: compañía -> sistema -> cell -> versión.
Un emulador no es lo mismo que un sistema (mGBA cubre GB, GBC y GBA).

## Repositorios

- `hive-core/abi`: este contrato.
- `hive-core`: backend (Kotlin + NDK).
- `comb-app`: frontend (Kotlin Multiplatform + Compose Multiplatform).
- `hive-cells`: CI y adaptadores de cada emulador, publica el índice firmado.

## Decisiones pendientes

- Licencia del proyecto (depende de las licencias de cada emulador: GPL, MPL, no comercial).
- Formato exacto del manifest.

## `set_pointer` (opcional, añadido tras la v1)

Último miembro de `hive_cell_api`: `hive_result (*set_pointer)(int down, int x, int y)`. Un dedo o ratón sobre el cuadro de vídeo; `x` e `y` van de 0 a 32767 sobre el último cuadro presentado. Lo usan las cells con pantalla táctil (DS). Como se añadió al final, el host solo lo llama si `struct_size` lo cubre y no es `NULL`; `tests/check.py` fija ese orden.

## `hive_init_params.shared_dir`
Carpeta de lectura y escritura común a todos los juegos de un sistema (Hive usa `saves/<sistema>/shared/`), para datos del jugador y no de un juego, como una memory card de PlayStation. Es un miembro añadido al final: léelo solo si `struct_size` lo cubre y trátalo como "ninguna" si es NULL. Las cells que no lo conocen siguen funcionando.

## `hive_cell_api.next_disc`
Miembro opcional añadido al final (léelo solo si `struct_size` lo cubre): pasa al siguiente disco de un juego de varios, dando la vuelta, como si el jugador abriera la tapa y pusiera otro. Devuelve en `*index` el disco ya puesto (desde 0) y en `*count` cuántos hay; `HIVE_ERR_UNSUPPORTED` si el juego tiene uno solo. Lo llama el host en el hilo del emulador, entre cuadros.

## `hive_content.path`
Hive la rellena cuando el juego es un archivo con ruta (`file:`), no cuando viene de un `content:` URI ni de un `.zip`. Una cell de discos (PlayStation) la necesita para encontrar los archivos que un `.cue` nombra; si es NULL puede resolver el descriptor con `/proc/self/fd/<fd>`.

## Licencia

MIT (`LICENSE`). El contrato es permisivo a propósito: cualquiera puede escribir una cell o un cliente de Hive sin quedar atado a la GPL.
