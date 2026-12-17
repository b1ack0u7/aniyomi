# Matriz de pruebas de Sync: Pixel emisor y tablet receptora

Documento canónico único de la matriz de aceptación de Aniyomi Sync (especificación de casos,
fixtures, protocolo de ejecución, estrategia por grupos y estado consolidado).

Referencias relacionadas:

- **En Aniyomi**: [integración del cliente Android](sync-v3-client.md),
  [flujo de ejecución por rondas](sync-matrix-workflow-experiment.md) y
  [pruebas en Android](../AGENTS.md#pruebas-en-android).
- **En Latte-backend**: [comportamiento de sync](https://github.com/b1ack0u7/Latte-backend/blob/main/docs/sync.md),
  [desarrollo local](https://github.com/b1ack0u7/Latte-backend/blob/main/docs/development.md) y
  [contrato HTTP v3](https://github.com/b1ack0u7/Latte-backend/blob/main/docs/sync-v3.openapi.yaml).

## Resumen de alcance y estado consolidado

La matriz define **111 filas base** (**86 P0**, **24 P1**, **1 P2**; al menos **191 instancias por pila**
antes de expandir variantes de orden de llegada, lifecycle o transporte). Una fila solo queda
aprobada cuando completan todas sus instancias y variantes aplicables; las pruebas JVM/SQLite
no sustituyen ejecuciones Android cuando el caso exige gestos reales o integración viva.

Corte consolidado tras las campañas locales registradas en la carpeta privada (ignorada por Git)
`scripts/local/sync-matrix-small-20261204/` (`g1`–`g9`, `controlled-source` y `local-staging`):

- **103 filas aprobadas** en sus instancias requeridas (combinando candidatos `.debug` `C1`–`C19`
  y entorno aislado `local-staging` `.dev`).
  - *Nota de acreditación*: **98 filas** cuentan con verificación Android viva (o Android + JVM-INT);
    **5 filas de inyección HTTP fina** (`AJU-13`, `AJU-14`, `AJU-15`, `MIG-03`, `MIG-05`) cuentan con
    acreditación determinista `JVM-INT` en `C12` sin proxy HTTP vivo sobre Android.
- **3 filas parciales o incompletas**:
  - `RED-01` (G3): captura-lista AM aprobada (`C5`); arranque frío bloqueado históricamente.
  - `UX-02` (G3): **16/24** celdas aprobadas en `C8` (Settings 8/8, Progress 8/8); Review 0/8 diferida
    por decisión del usuario al cerrar administrativamente G3.
  - `ORG-07` (G4): renombre + membresía aprobados AM (`C8`); variante de órdenes divergentes bloqueada
    por precondición (filas locales sin binding).
- **2 filas acotadas por alcance de una sola cuenta Cognito** (autorización explícita del usuario):
  - `REC-10` (G5): invalidación por sesión/privacidad aprobada (`C12`); subvariante `switch_account` excluida.
  - `PRI-07` (G5): excluida del alcance de una sola cuenta (requiere dos cuentas Cognito dedicadas).
- **3 filas pendientes en G10**: `UX-01`, `UX-03`, `UX-04`.

| Grupo | Operaciones | Filas | Aprobadas | Pendientes / parciales / excluidas | Alcance y candidatos principales |
| --- | --- | --- | --- | --- | --- |
| G1 | Biblioteca, favoritos y categorías | 5 | 5 | 0 | Cerrado (`C1` ORG-03; `C3` ORG-01/05/10, MAR-07). |
| G2 | Marcadores, completado manual y admisión | 6 | 6 | 0 | Cerrado (`C3` + `C4-HOOK` CAT-03 INT; clean repeat `C5-CLEAN`). |
| G3 | Lectura, reproducción y lifecycle | 10 | 8 | 2 (`RED-01` parcial, `UX-02` 16/24) | Cerrado administrativamente por el usuario (`C5`–`C8`). |
| G4 | Concurrencia y decisiones | 18 | 17 | 1 (`ORG-07` parcial) | `C8`/`C9`; `ORG-09` cerrada en `controlled-source` (`C19`). |
| G5 | Ciclos, historial, privacidad y cuenta | 12 | 10 | 2 (`REC-10` parcial, `PRI-07` excluida) | Cerrado en alcance de 1 cuenta (`C9`–`C12`). |
| G6 | Ajustes y repositorios | 15 | 15 | 0 | Cerrado (`C12`: AJU-01..12 Android/JVM-INT; AJU-13..15 JVM-INT). |
| G7 | Catálogo disperso, temporadas y migración | 9 | 9 | 0 | `C12` + `controlled-source` (`C15`/`C19` para CAT-04/05, ORG-08). |
| G8 | Incorporación, extensiones y backups | 22 | 22 | 0 | `C1` (`VAC-01..04`), `C12`–`C15` y `local-staging` `.dev` (`VAC-06/09/11`, `BAK-06`). |
| G9 | Fallos de transporte, autenticación y scheduler | 10 | 10 | 0 | `RED-08` (`C15`) + `RED-02/03/05/06/07/09/10/11/12` en `local-staging` (`.dev`). |
| G10 | Escala y estados globales de UX | 4 | 1 | 3 (`UX-01`, `UX-03`, `UX-04`) | `CAT-01` aprobada con F5 (250 hijos AM) en `local-staging` `.dev`. |
| **Total** | **G1–G10** | **111** | **103** | **8** | **98 Android vivo + 5 JVM-INT; 3 pendientes (`UX-01/03/04`)** |

> [!NOTE]
> El historial granular por ronda, manifiestos de candidatos, hashes SHA-256, cortes SQLite y
> evidencias privadas permanecen fuera de Git bajo `scripts/local/sync-matrix-small-20261204/`.
> No versionar credenciales, payloads ni dumps en documentación.

---

## Dispositivos, alcance y registro previo

| Alias | Dispositivo | Papel inicial | Papel durante la campaña |
| --- | --- | --- | --- |
| P | Emulador Pixel | Emisor de la biblioteca y del primer estado | Publica, recibe, resuelve y vuelve a publicar |
| T | Emulador tablet | Receptor inicialmente vacío | Recibe y después emite cambios hacia P |

Ambos usan la misma cuenta Cognito y colección en un entorno de validación identificado. Cada
instalación conserva su propio writer; anime y manga mantienen bases, scopes y cursores separados.
Emisor/receptor son papeles de la prueba, no una configuración de maestro/réplica ni prioridad del
teléfono sobre la tablet.

- **AM**: ejecutar dos instancias independientes, una manga y otra anime. No dar una por aprobada
  a partir de la otra.
- **A**: solo anime; temporadas, filler y reproductor no tienen equivalencia directa en manga.
  **M**: solo manga; páginas y lector.
- **G**: cuenta, ajustes o transporte compartido; comprobar además que no daña ninguna pila. Una
  fila AM puede tener varias variantes de orden o lifecycle.
- **P0**: pérdida de datos, privacidad o flujo central; bloquea aceptación.
  **P1**: cobertura funcional requerida. **P2**: escala o compatibilidad ampliada.
- **UI**: gestos sobre la app real. **INT**: requiere además control de transporte, servicio o
  inspección durable. INT sigue necesitando los dos APK cuando verifica convergencia; no se
  sustituye por un loopback JVM.

La vía indica cómo provocar el caso, no toda su cobertura: un gesto UI no acredita por sí solo
procedencia causal, atomicidad, digest o ACK. Esos oráculos requieren la evidencia técnica E y las
observaciones INT que correspondan. Una captura que muestra el mismo valor en ambos dispositivos
acredita solo esa igualdad visible.

Sync continuo, ajustes/componentes y backups fechados son flujos diferentes. Las pruebas de backup
verifican sus cruces con Sync; no implican que cada cambio de progreso cree una copia `.tachibk`.
Restaurar un dump del servidor queda fuera de esta campaña Android y requiere su procedimiento
operativo independiente.

### Registro previo obligatorio

Completar esta ficha en el estado de campaña antes de comenzar; los seriales y hashes no se suponen
a partir de campañas anteriores. No se requiere snapshot de AVD ni un nombre de entorno fijo.

| Dato | Pixel P | Tablet T |
| --- | --- | --- |
| Serial ADB explícito | Pendiente | Pendiente |
| Modelo / Android / API / ABI | Pendiente | Pendiente |
| Tamaño de página (si se valida compatibilidad nativa) | Pendiente | Pendiente |
| APK: ruta / variante / versión / package ID / firma | Pendiente | Pendiente |
| SHA-256 del archivo y comprobación del paquete instalado | Pendiente | Pendiente |
| Revisión de código / fecha del binario | Pendiente | Pendiente |
| Cuenta de prueba (alias, sin tokens) / colección / instalación | Pendiente | Pendiente |
| Estado inicial de anime, manga, ajustes y Sync | Pendiente | Pendiente |

Registrar también URL y versión del backend, capacidades anunciadas, generación de recuperación,
permisos activos, red y batería de ambos AVD. Para aceptación usar el mismo candidato en ambos;
las diferencias de ABI se registran con sus hashes.

```sh
adb devices -l
adb -s <serial> shell getprop ro.product.model
adb -s <serial> shell getprop ro.build.version.release
adb -s <serial> shell getprop ro.build.version.sdk
adb -s <serial> shell getprop ro.product.cpu.abi
adb -s <serial> shell getconf PAGE_SIZE
sha256sum <apk>
adb -s <serial> shell dumpsys package <package-id>
```

Usar identidades y datos dedicados a validación. Una cuenta o scope nuevo permite ensayar vacío
sin borrar producción ni reinterpretar «quitar de biblioteca» como «eliminar toda la cuenta». No
ejecutar reseteos masivos para preparar los casos.

---

## Fixtures (`F0`–`F5`)

| Fixture | Preparación reproducible |
| --- | --- |
| **F0**, vacío real | Sin favoritos, categorías de usuario, progreso, bookmarks ni historial en ambas pilas. Sin operaciones antiguas pendientes ni controles sin recibir. Registrar aparte si existen ajustes explícitos; sus defaults visuales no equivalen a valores guardados. |
| **F1**, biblioteca pequeña | Por pila: obras X e Y favoritas de fuente pública y localizadores estables; X con al menos 12 capítulos/episodios, Y con 3. Manga: al menos 30 páginas por capítulo seleccionado. Anime: medio reproducible de al menos 10 minutos. Categorías «En curso» y «Pendiente», con X en la primera e Y en la segunda. Resto sin progreso/bookmarks/historial salvo lo indicado por el caso. |
| **F2**, base compartida | P prepara F1 y lo incorpora mediante revisión cuando corresponda: hijos 1–2 de X completados, hijo 4 con bookmark y, como última acción de progreso, hijo 3 a página índice 10 en manga o 120000 ms en anime, aún no completado. T recibe ese corte sin iniciar su propia lectura/reproducción. Verificar continuación única al hijo 3, mismos ciclos y ausencia de conflictos/pendientes en ambos; cerrar sesiones activas antes de clonar la preparación de cada caso. |
| **F3**, incorporación ocupada | P y nube con F2; T tiene una obra exclusiva Z, una coincidencia exacta X con progreso propio y categorías homónimas con IDs SQLite distintos. Capturar inventario previo en ambos. |
| **F4**, privacidad | Una obra pública, una fuente en incógnito/privada según la política de la app y una obra de fuente Local por pila. Ningún dato personal real. |
| **F5**, escala | Catálogo y diario sintéticos/controlados de tamaño pequeño y grande; registrar obras, hijos, eventos, componentes y bytes. Incluir hijos intactos y estado personal disperso. |

Guardar localizadores de fuente/obra/hijo y hashes de fixtures en la evidencia privada. Los números
3 y 4 de esta guía son etiquetas humanas: la comparación se hace por identidad, nunca solo por título,
número visible o ID SQLite. Comprobar la correspondencia entre página visible e índice persistido
antes de medir manga. Para anime, pausar y exportar la posición persistida; no comparar el reloj de
un reproductor que sigue avanzando. No usar fuentes externas inestables como único oráculo del test
de progreso.

---

## Protocolo de ejecución y oráculo

1. Cada fila parte del fixture indicado, verificado de nuevo. Documentar la forma de prepararlo; un
   caso fallido no se usa como base del siguiente.
2. **S(P→T)** significa: confirmar primero la escritura local P; dejar publicar P; dejar recibir y
   confirmar T; comprobar T y después volver a comprobar P. No significa restaurar un backup.
   **S(T→P)** invierte esos papeles.
3. **Concurrente** significa partir del mismo corte común (F2 salvo variante explícita), desconectar
   ambos, hacer las acciones sin que ninguna observe a la otra y reconectar. Ejecutar con P
   publicando primero y, desde un fixture independiente, con T primero. Una llegada HTTP anterior no
   convierte una acción concurrente en observada.
4. **Observado** significa que el segundo dispositivo recibió el primer cambio y abrió una
   sesión/vista nueva sobre ese estado antes de actuar. Conservar una pantalla antigua
   deliberadamente es otra variante y debe quedar registrada.
5. Esperar convergencia con evidencia de colas locales, cursores/ACK durables y revisiones de
   componentes. El mensaje «sincronizado» de una sola pantalla no basta. Registrar la última
   operación y el tiempo hasta estado estable en ambos.
6. Umbrales diagnósticos iniciales: **120 s** para un delta pequeño con red sana y **600 s** para
   bootstrap/reintento, respetando `Retry-After`. Son umbrales de diagnóstico, no SLA del producto:
   al excederlos guardar estado y marcar bloqueado por entorno o fallido con causa, nunca aprobado por
   espera indefinida. WorkManager no tiene ejecución puntual garantizada; registrar sus constraints y
   ventana de observación.
7. Volver a abrir ficha y repetir Sync sin acciones de negocio. Debe mantener el resultado sin nuevas
   mutaciones/conflictos; son admisibles consultas/ACK de transporte. Abrir lector/reproductor es una
   variante separada: puede registrar actividad/checkpoints legítimos, que se comparan con los gestos
   efectuados. No exigir outbox idéntico después de una lectura o reproducción nueva.

La convergencia exige igualdad del **estado compartido normalizado**: favoritos, membresías,
progreso/ciclo, bookmarks, historial elegible, conflictos y decisiones aceptadas. No exige igualdad
binaria de SQLite, writers, IDs locales, cachés, catálogos completos, archivos descargados ni ajustes
excluidos. En conflictos ambos deben conservar las alternativas; converger a un conflicto pendiente
no acredita su resolución. Una cancelación de revisión no autoriza elegir una alternativa.

**Evidencia mínima por caso (`E`)**: capturas P/T antes y después, pasos/horas, localizadores
anonimizados, comparación normalizada del estado persistido y logcat acotado al caso. Para **INT**,
añadir revisiones/cursores, pendientes y request IDs o logs autorizados de API, sin tokens. Si el APK
no permite inspección SQL segura, registrar ese límite y obtener evidencia por una vía de diagnóstico
autorizada; una comprobación técnica no observable queda pendiente, no se infiere por la UI.

---

## Estrategia operativa por grupos y rondas

Cada ID pertenece a un único grupo principal (`G1`–`G10`). Las comprobaciones transversales pueden
compartir un recorrido si cumplen sus precondiciones y registran resultados independientes; no se
cuentan dos veces ni comparten veredicto sin su propia evidencia `E`.

| Grupo | IDs de la matriz | Precondición principal |
| --- | --- | --- |
| G1 | ORG-01, ORG-03, ORG-05, ORG-10, MAR-07 | F1; favoritos y membresías observados; identidades diferentes controladas. |
| G2 | MAR-01, MAR-05, MAR-06, PRO-10, PRO-12, CAT-03 | F2 para las filas que lo exigen; reservar hijos intactos; hook de fallo de outbox CAT-03. |
| G3 | PRO-01, PRO-02, PRO-03, PRO-04, PRO-05, PRO-13, PRO-14, RED-01, RED-04, UX-02 | Fuentes confiables, catálogo local P/T, medios controlados y F2 real verificado; red y lifecycle observables. |
| G4 | PRO-06, PRO-07, PRO-08, PRO-09, PRO-11, MAR-02, MAR-03, MAR-04, ORG-02, ORG-04, ORG-06, ORG-07, ORG-09, REC-01, REC-02, REC-03, REC-04, REC-05 | Corte común independiente por orden/variante; red realmente offline; resolver solo alternativas mostradas. |
| G5 | REC-06, REC-07, REC-08, REC-09, REC-10, PRI-01, PRI-02, PRI-03, PRI-04, PRI-05, PRI-06, PRI-07 | F2/F4; barreras y sesiones verificadas; dos cuentas dedicadas para PRI-07 y `switch_account`; ventanas de reloj/privacidad reversibles. |
| G6 | AJU-01..15 | Acuerdos por referencia; claves/tipos allowlist; tombstones y hooks de descriptor/CAS/ACK para INT. |
| G7 | CAT-02, CAT-04, CAT-05, MIG-01, MIG-02, MIG-03, MIG-04, MIG-05, ORG-08 | Fuentes/catálogos controlables; parejas de migración revisadas; variantes de páginas/capacidades y sesión activa. |
| G8 | VAC-01..12, EXT-01..04, BAK-01..06 | Reservar F0/scopes nuevos y F3; APKs públicos verificables, S3 y revisión de componentes; entorno de recuperación aislado. |
| G9 | RED-02, RED-03, RED-05, RED-06, RED-07, RED-08, RED-09, RED-10, RED-11, RED-12 | Proxy/hooks reproducibles de commit/ACK/corrupción y capacidades; token/familia; scheduler y constraints identificados. |
| G10 | CAT-01, UX-01, UX-03, UX-04 | F5 reservado para escala; métricas por fase/corte; estados UI recolectables también en grupos anteriores. |

### Preparación G0 antes de ejecutar una familia

1. Registrar candidato, SHA instalado P/T, firma, seriales, ABI/API, backend, capacidades,
   cuenta/colección y writers. Comprobar biblioteca, cursores, colas, conflictos y revisiones
   requeridas. No reutilizar PID tras reinicio/update.
2. Separar F1 funcional y F5. Para leer/ver, ambos deben disponer del catálogo y los medios
   controlados. Recibir estado causal sparse no acredita hijos físicos ni archivo reproducible.
   Conservar un hijo intacto sin binding para CAT-03.
3. Cuando la ronda lo requiera, preparar y verificar F2 en ambos: ciclos, completados, posición real
   persistida, bookmark y continuación única. Una restauración para preparar catálogo debe revisar
   valores compatibles con el estado actual; no escribir defaults false sobre progreso recibido sin
   decisión explícita ni fabricar filas mediante SQL.
4. Reservar instalación/cuenta/scope vacío para VAC-06/09/11 y variantes con F0 o receptor nuevo,
   verificando ausencia real de ajustes portables explícitos y componentes remotos (el onboarding
   puede guardar valores). No clonar writers, restaurar SQLite vieja contra un servidor adelantado
   ni purgar producción.
5. Inventariar los medios de INT: pérdida de respuesta tras commit, punto pre/post SQLite y ACK,
   429/Retry-After, 403/refresh, respuestas antiguas, hashes/confirmaciones corruptos, revisión de
   una pila y capacidades opcionales. La generación de recuperación requiere entorno aislado y
   procedimiento oficial; nunca editar Mongo para abrir el gate.
6. Para BAK-05/RED-08 identificar scheduler y constraints; no dejar una campaña esperando
   indefinidamente sin registrar el límite observado.

Un recurso ausente se marca **BLOQUEADO** cuando se evalúa su precondición; no se cambia toda la
tabla a bloqueada por planificación ni se considera fallo del producto sin reproducirlo.

### Orden recomendado, incidencias y fixes

- Trabajar en rondas de **3–6 filas** agrupadas por operación y dependencia (ver también
  [sync-matrix-workflow-experiment.md](sync-matrix-workflow-experiment.md)).
- Un único propietario de UI coordina P/T por ronda; el coordinador centraliza Gradle, candidatos y
  aceptación. No operar el mismo AVD desde dos agentes ni lanzar builds concurrentes.
- Reutilizar preparación únicamente cuando el estado final de un caso satisface la base del
  siguiente; cada fila conserva sus aserciones, instancias y evidencia `E`.

| Tipo de incidencia | Acción en la ronda | Qué puede seguir |
| --- | --- | --- |
| Pérdida, privacidad, corrupción, confirmación indebida o bloqueo común | Parar los dependientes, exportar caso mínimo y corregir antes de continuar esa ruta. | Otros grupos con estado y autoridad independientes, sin usar el resultado fallido como base. |
| Funcional aislada, reproducible y sin contaminar fixture | Registrar `FALLIDO` y agrupar fixes compatibles al cerrar la ronda. | Casos cuya precondición no depende de ese resultado. |
| Visual/copia no bloqueante | Conservar evidencia y hacer ronda de UI posterior. | Cobertura funcional observable; si impide decidir o verificar, deja de ser no bloqueante. |
| Harness, fuente, permiso o entorno ausente/inestable | Diagnosticar primero el medio; marcar `BLOQUEADO` con acción de desbloqueo. | Familias que no necesitan ese medio. No cambiar producto para compensar un gesto equivocado. |

Flujo de fixes:

1. Reproducción mínima y regresión apropiada (JVM/SQLite para invariantes; Android para
   gesto/lifecycle, Cognito/S3 o comportamiento que lo exige).
2. Cambios acotados y compatibles; evaluar anime y manga por separado.
3. Agrupar cambios de producto para generar un APK por ronda (un ajuste solo de harness o docs no
   obliga a compilar). Ejecutar pruebas dirigidas, `spotlessCheck` y `testReleaseUnitTest` al cerrar
   el candidato.
4. Retestar reproducción, variantes afectadas y smoke relevante. Conservar el fallo histórico y
   registrar resultado nuevo; actualizar mapa de impacto por ID (**repetir**, **no afectado con
   justificación de diff** o **cobertura pendiente**).
5. Al terminar la sesión de compilación/validación (también tras fallos o cancelaciones), ejecutar
   `./gradlew --stop` con el mismo Gradle user home, verificar y terminar solo daemons/workers propios
   idle/orphan (nunca `pkill java`).

### Retención de APKs y criterio de aceptación

- Inventariar ruta, SHA-256, tamaño y función antes de limpiar APKs; no depender de
  `app/build/outputs/apk/` como archivo histórico. Conservar el candidato actual en ruta canónica, el
  rollback necesario y los binarios referenciados por evidencias históricas.
- Verificar identidad por hash antes de retirar splits/copias sin referencias; guardar manifiesto de
  eliminaciones sin borrar fixtures, `.tachibk`, logs, capturas, snapshots SQL ni datos de AVD.
- **Criterio de salida**: todos los `P0` y `P1` aplicables pasan en sus instancias manga/anime sin
  pérdida ni filtración de datos, con revisiones requeridas cerradas. Un `P2` omitido requiere
  motivo. Capacidades opcionales no anunciadas se registran con su fallback; no se omiten flujos
  Core con «NO APLICA».
- **Estados admitidos**: `PENDIENTE`, `APROBADO`, `FALLIDO`, `BLOQUEADO`, `OMITIDO` o `NO APLICA`
  con motivo. Al añadir o retirar una fila, actualizar su grupo, recuentos e instancias mínimas en
  este documento.

---

## 1. Vacío, alta e incorporación

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| VAC-01 | P0 / AM / UI+INT | G8 | APROBADO (`C1`) | F0 en P, T y nube. Activar Sync en P y publicar sin editar. Repetir. | La carga vacía termina sin obras ni actividad ficticia, error ni bucle de publicación. Solo se admite metadata técnica necesaria. |
| VAC-02 | P0 / AM / UI+INT | G8 | APROBADO (`C1`) | Nube vacía y T en F0. Iniciar T y descargar/sincronizar dos veces. | La descarga vacía termina; biblioteca sigue vacía y cursor durable válido. Sin spinner permanente ni «datos corruptos» por ausencia de datos. |
| VAC-03 | P0 / AM / UI+INT | G8 | APROBADO (`C1`) | Ambos F0; abrir Sync simultáneamente y reiniciar las apps. | Dos instalaciones válidas; ninguna declara favoritos/progreso por defaults. Estado estable y vacío al reconectar. |
| VAC-04 | P0 / AM / UI | G8 | APROBADO (`C1`) | P con F1 y nube nueva; T vacío. Incorporar P mediante revisión y S(P→T). | T recibe favoritos, organización y estado personal admitidos; no duplica obras. Vacío en T no se publica como borrado de P. |
| VAC-05 | P0 / AM / UI+INT | G8 | APROBADO (`C15` + `C12` JVM-INT) | P/nube con F2 y T vacío; iniciar T, solicitar Sync y observar su primer pase antes de que tenga incorporación aprobada. | No publica la ausencia local como borrado ni escrituras de biblioteca sin aprobación. El coordinador recibe antes de habilitar publicación; no forzar un orden contrario al flujo real. Completar recuperación/incorporación y comprobar F2. |
| VAC-06 | P0 / AM / UI | G8 | APROBADO (`local-staging` `.dev`) | Nube vacía, T ya tiene F1 local. Activar recepción y cancelar la incorporación. | No se borra T ni se publica su biblioteca sin aceptar la revisión. Confirmar después solo una selección y comprobarla en P. |
| VAC-07 | P0 / AM / UI | G8 | APROBADO (`C15`) | F3. Revisar incorporación de T: aceptar Z y una decisión explícita para X/categorías. | Se respeta la selección; Z aparece una vez, X conserva las decisiones revisadas y los nombres iguales no fusionan identidades por sí solos. |
| VAC-08 | P0 / AM / UI+INT | G8 | APROBADO (`C15` + `C12` JVM-INT) | F3. Cerrar app en la revisión, reiniciar y cancelar. | El estado local previo sigue presente; no queda una incorporación parcial presentada como confirmada ni se pierden pendientes. |
| VAC-09 | P1 / AM / UI | G8 | APROBADO (`local-staging` `.dev`) | Partir F0 con Sync habilitado; agregar datos solo en anime manteniendo manga vacía. Repetir desde preparación nueva con datos solo en manga. | Una pila vacía no bloquea el intercambio de la otra. No presupone un interruptor de Sync por pila: el perfil tiene habilitación global. El aislamiento ante revisión se prueba en RED-11. |
| VAC-10 | P0 / AM / UI+INT | G8 | APROBADO (`C14` + `C12` JVM-INT) | F2; en T quitar explícitamente todos los favoritos, sincronizar y reabrir. | Las retiradas explícitas se propagan. No se confunden con instalación vacía; progreso e historial elegible no se borran por quitar favoritos. |
| VAC-11 | P1 / G / UI+INT | G8 | APROBADO (`local-staging` `.dev`) | Cuenta nueva, sin ajustes portables guardados en P ni componentes remotos. Ejecutar carga y descarga de ajustes. | No hay error por inventario vacío ni se fabrican tombstones para defaults no guardados. |
| VAC-12 | P0 / AM / UI+INT | G8 | APROBADO (`C15` + `C12` JVM-INT) | Desde F2 retirar Y y borrar historial en P; confirmar ambos controles y conservar X con progreso. Registrar ese corte. Reincorporar T vacío mediante el flujo de nueva/reemplazada instalación y writer revisado, sin reutilizar una identidad vieja por copia de archivos. | T recibe X/progreso actuales, Y sigue fuera de favoritos y el historial excluido no vuelve. La generación antigua se ensaya aparte en BAK-06; este caso no acredita recuperación de servidor. |

## 2. Avance, retroceso y continuidad de lectura/reproducción

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| PRO-01 | P0 / M / UI | G3 | APROBADO (`C5`) | F2; P abre hijo 3, avanza índice 10→15, sale y S(P→T). T continúa hasta 20 y S(T→P). | Ambos conservan cada avance; abrir en el otro retoma la posición persistida correcta sin reiniciar a cero. |
| PRO-02 | P0 / A / UI | G3 | APROBADO (`C5`) | F2; P reproduce hijo 3 de 120000 a 180000 ms, pausa/sale y S(P→T). T continúa hasta 240000 y S(T→P). | Reanudación coherente con el checkpoint persistido y el mismo medio. Registrar precisión de checkpoint y duración; no exigir un frame exacto de reproducción. |
| PRO-03 | P0 / AM / UI | G3 | APROBADO (`C6`) | F2; P completa hijo 3, pasa a 4, guarda posición y S(P→T). | Completado de 3 y posición/continuación de 4 coherentes; T no vuelve a 3 por una respuesta atrasada. |
| PRO-04 | P0 / AM / UI | G3 | APROBADO (`C5`) | T observa el avance previo de P. T retrocede explícitamente en hijo 3: índice 10→5 o 120000→60000 ms; S(T→P). | Se conserva el retroceso observado sin aplicar un máximo con la posición anterior; sin conflicto artificial. |
| PRO-05 | P0 / AM / UI | G3 | APROBADO (`C6`) | F2; desde una sesión nueva, T vuelve del hijo 3 al hijo 2, guarda nueva posición y S(T→P). | Las posiciones por hijo permanecen; la continuación refleja la acción observada. No convierte otros hijos a no leídos salvo gesto explícito. |
| PRO-06 | P0 / AM / UI | G4 | APROBADO (`C9`) | F2; concurrentemente P avanza hijo 3 a 15/180000 y T a 20/240000 en la misma rama de avance. | Converge al mayor avance compatible; conserva ambas procedencias, sin elegir por reloj ni pedir revisión innecesaria. |
| PRO-07 | P0 / AM / UI | G4 | APROBADO (`C9`) | F2; concurrentemente P avanza a 20/240000 y T retrocede explícitamente a 5/60000 en hijo 3. | Conflicto con ambas intenciones y revisión requerida; no gana automáticamente el máximo. Resolver y comprobar propagación en REC-01. |
| PRO-08 | P0 / AM / UI | G4 | APROBADO (`C9`) | Variante PRO-07: T retrocede y luego avanza un poco en esa misma sesión antes de reconectar. | El checkpoint conserva la rama de retroceso; no se disfraza como avance compatible que borre la intención. |
| PRO-09 | P0 / AM / UI | G4 | APROBADO (`C9`) | F2; offline P progresa en hijo 3 y T en hijo 4. Reconectar en ambos órdenes. | Conserva posición de ambos hijos y presenta elección de continuación si es ambigua; no descarta un hijo por su número. |
| PRO-10 | P0 / AM / UI | G2 | APROBADO (`C3`) | F2; P marca hijo 3 completado y T observa. T lo marca no leído/no visto y sincroniza. | El false explícito observado se propaga. No se pierde por tratarlo como default ausente ni se vuelve a completar por replay. |
| PRO-11 | P0 / AM / UI+INT | G4 | APROBADO (`C9`) | F2 con hijo 3 incompleto pero posición parcial positiva; aislar P/T. P alcanza completado automático; T selecciona ese hijo y «no leído/no visto» (el progreso parcial hace disponible la acción). Verificar que T emite SetCompletion(false, manual=true), no un gesto sin efecto, y registrar también su Reposition(0). | Conflicto true/false conservado hasta revisión; completar automáticamente no pisa la intención manual. El retroceso a cero concurrente puede añadir conflicto de posición/continuación: resolver todos los campos, sin atribuirlos solo a completado. |
| PRO-12 | P1 / AM / UI+INT | G2 | APROBADO (`C3`) | F2; marcar en lote hijos 5–8 completados, sincronizar y después desmarcar 6–7 desde T. Preparar además posición positiva/bookmark en uno de los hijos seleccionados antes de desmarcar. | Exactamente los seleccionados cambian completado; «no leído/no visto» desde ficha también lleva sus posiciones a cero. Bookmarks y posiciones de hijos ajenos permanecen; no exigir conservar la posición de 6–7. |
| PRO-13 | P0 / AM / UI+INT | G3 | APROBADO (`C5`) | F2; guardar avance offline, cerrar proceso y reabrir antes de reconectar. | El cambio confirmado localmente sobrevive y llega una vez al otro dispositivo. Separar un cierre antes del commit, que no acredita persistencia. |
| PRO-14 | P1 / AM / UI | G3 | APROBADO (`C6`/`C7`/`C8`) | Avanzar, rotar, ir a fondo/primer plano y cambiar entre hijos; repetir cerrando la Activity. S en cada sentido. | No hay regresión de checkpoint, duplicación de actividad ni pérdida por lifecycle. Registrar cada variante; caída del AVD es caso interrumpido. |

## 3. Bookmarks y campos independientes

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| MAR-01 | P0 / AM / UI | G2 | APROBADO (`C3`) | F2; P agrega bookmark a hijo 5; S(P→T); T lo quita tras observar; S(T→P). | true y false llegan correctamente y persisten tras reiniciar. |
| MAR-02 | P1 / AM / UI | G4 | APROBADO (`C8`) | Ambos agregan bookmark al mismo hijo sin bookmark estando offline. | Un valor true convergente; sin duplicados visuales ni conflicto por dos acciones equivalentes. |
| MAR-03 | P0 / AM / UI+INT | G4 | APROBADO (`C8`) | F2, hijo 4 con bookmark; P abre ficha y queda offline antes de los cambios de T. T retira y vuelve a agregar en sesiones válidas, confirmando true. P retira offline usando su observación aún válida; después reconectar. | true y false concurrentes conservan alternativas. Comprobar operaciones y bases: la acción P no observó el true nuevo de T. Si una vista caduca por privacidad/provider/identidad, su bloqueo es correcto y no genera esta prueba; reconstruir la concurrencia con sesiones válidas. |
| MAR-04 | P0 / AM / UI | G4 | APROBADO (`C8`) | Offline P avanza hijo 3 y T agrega bookmark al mismo hijo. | Avance y bookmark se combinan; un campo no sobrescribe al otro. |
| MAR-05 | P1 / AM / UI | G2 | APROBADO (`C3`) | P aplica/quita bookmarks en lote; T cambia uno tras observar y sincroniza. | Solo cambian los hijos elegidos, manteniendo progreso y completado. |
| MAR-06 | P1 / A / UI | G2 | APROBADO (`C3`) | T cambia filler de un episodio mientras P cambia bookmark/progreso de otro. Sincronizar. | Filler independiente conservado; no se aplica a manga ni se pierde al resolver bookmark. |
| MAR-07 | P0 / AM / UI | G1 | APROBADO (`C3`) | Quitar X de biblioteca, modificar su bookmark por un recorrido admitido y volver a agregar X. | Estado personal no se elimina por la retirada de favorito; la readmisión no crea una identidad duplicada. |

## 4. Biblioteca, categorías y temporadas

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| ORG-01 | P0 / AM / UI | G1 | APROBADO (`C3`) | P agrega Z a biblioteca; S(P→T). T la quita tras observar; S(T→P). | Alta y retirada explícitas convergen; sin resurrección en otra pasada. |
| ORG-02 | P0 / AM / UI+INT | G4 | APROBADO (`C8`) | F2 con X favorita; P abre ficha y queda offline. T quita y vuelve a agregar X confirmando cada acción; P quita offline desde observación válida anterior al alta de T. Reconectar y comprobar bases/operaciones. | Favorito true/false concurrentes se conservan para revisión; retirar favorito no borra progreso ni historial. No usar una vista cuya autoridad/provider haya caducado para fabricar el conflicto. |
| ORG-03 | P1 / AM / UI | G1 | APROBADO (`C1`) | P crea categoría, mueve X a ella y renombra tras S(P→T). | T conserva identidad y membresía tras renombre, con sus propios IDs SQLite. |
| ORG-04 | P0 / AM / UI | G4 | APROBADO (`C8`; ambos órdenes) | Crear categorías con nombre idéntico offline en P y T; incorporar y asociar mediante revisión. | No se fusionan por nombre; asociación explícita conserva miembros y procedencias. |
| ORG-05 | P0 / AM / UI | G1 | APROBADO (`C3`) | T observa membresías de X; quita la última categoría y S(T→P). | La membresía explícitamente vacía se propaga; no se repone una categoría por omisión. |
| ORG-06 | P0 / AM / UI | G4 | APROBADO (`C8`) | P borra categoría mientras T agrega/mueve una obra a ella offline. | La eliminación no hace cascada silenciosa sobre intención concurrente; revisión conserva candidatos y la obra. |
| ORG-07 | P1 / AM / UI | G4 | PARCIAL (`C8`; orden divergente bloqueado) | P renombra categoría mientras T agrega una obra; después probar dos reordenamientos divergentes offline. | Renombre y membresía independientes se combinan; órdenes incompatibles requieren revisión. *(Renombre+membresía AM aprobados en `C8`; orden divergente bloqueado por precondición en filas locales sin binding).* |
| ORG-08 | P0 / A / UI | G7 | APROBADO (`C19` `controlled-source`) | Crear relación de temporadas X→Y y recibirla; cambiarla desde T tras observar. | La relación válida converge sin duplicar favoritos ni mezclar progreso de episodios. |
| ORG-09 | P0 / A / UI | G4 | APROBADO (`C19` `controlled-source`) | Offline P enlaza X→Y y T enlaza Y→X. Reconectar. | Se conserva la contradicción para revisión y no se proyecta un ciclo inválido como navegación válida. |
| ORG-10 | P0 / AM / UI+INT | G1 | APROBADO (`C3`) | Declarar dos obras con igual título/número de hijos pero distinta fuente o URL. Avanzar solo una. Repetir con URL de hijo igual bajo padres distintos. | No hay mezcla de favoritos, progreso, bookmark ni historial entre identidades diferentes. |

## 5. Reconciliación, decisiones y resets

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| REC-01 | P0 / AM / UI | G4 | APROBADO (`C9`) | Crear PRO-07; revisar en T, elegir el retroceso y S(T→P). Repetir eligiendo avance desde P. | Ambos quedan con la alternativa aceptada; conflicto cerrado, procedencia conservada y nuevas acciones permitidas sobre esa base. |
| REC-02 | P0 / AM / UI | G4 | APROBADO (`C8`) | Crear conflicto; abrir revisión y cancelarla; navegar/reiniciar. | No se publica una decisión ni se borra una alternativa. La discrepancia sigue disponible. |
| REC-03 | P0 / AM / UI+INT | G4 | APROBADO (`C9`) | Abrir revisión en P; producir otra acción no observada en T antes de confirmar P. | La decisión solo cubre lo mostrado: se revalida/rechaza si quedó obsoleta o mantiene conflicto con la rama no vista. Nunca la borra implícitamente. |
| REC-04 | P0 / AM / UI | G4 | APROBADO (`C9`) | Ambos reciben el mismo conflicto, se desconectan y eligen la misma alternativa. | Las decisiones equivalentes se consolidan; no aparece un conflicto artificial por sus distintos writers. |
| REC-05 | P0 / AM / UI | G4 | APROBADO (`C9`) | Repetir REC-04 eligiendo alternativas distintas. | Mantiene ambas decisiones como conflicto hasta una revisión posterior que observe las dos. |
| REC-06 | P0 / AM / UI | G5 | APROBADO (`C10`–`C12`) | F2; P resetea progreso de X y sincroniza. T recibe y comienza un avance nuevo. | Nuevo ciclo, posición cero/no completado inicial y nuevo progreso compartido; conserva bookmarks e historial elegible. |
| REC-07 | P0 / AM / UI+INT | G5 | APROBADO (`C10`–`C12`) | T queda offline en ciclo viejo; P resetea X y avanza en ciclo nuevo; T envía progreso antiguo tardío. | El progreso del ciclo retirado no sustituye al nuevo ni resucita completados antiguos. |
| REC-08 | P0 / AM / UI+INT | G5 | APROBADO (`C10`–`C12`) | Ambos resetean desde la misma base offline. P publica y avanza; después llega el reset equivalente de T. | El segundo reset equivalente no vuelve a cero el avance del sucesor. Registrar ciclos. |
| REC-09 | P0 / AM / UI+INT | G5 | APROBADO (`C10`–`C12`) | T recibe el reset de P y después vuelve a resetear. Probar además reset de un solo hijo. | Reset observado crea sucesor distinto; reset de hijo no reinicia los demás ni se aplica a otro ciclo. |
| REC-10 | P0 / AM / UI+INT | G5 | PARCIAL (`C12`; `switch_account` excluido) | Abrir revisión y después cerrar sesión, cambiar de cuenta o cambiar privacidad antes de confirmar. | La vista pierde autoridad y no escribe en la nueva cuenta/scope ni decide con un contexto privado caducado. *(Invalidación por cierre de sesión y privacidad aprobada AM en `C12`; `switch_account` excluido por alcance de 1 cuenta).* |

## 6. Ajustes, repositorios y permisos

Los ajustes portables usan comparación local/remoto/último acuerdo, no el máximo de progreso. Antes
de probar, registrar las claves y valores realmente persistidos. Ejemplo público comprobado en
código: `pref_theme_mode_key` (`DARK`/`LIGHT`). Para AJU-04 elegir una clave pública con al menos
tres valores admitidos y persistidos: el acuerdo inicial y dos valores distintos de ese acuerdo. Si
solo hay dos valores, uno de los dispositivos podría no haber cambiado respecto del acuerdo y no
habría colisión. Para AJU-03 elegir otra clave pública independiente. Comprobar claves y valores
contra `SharedSettingsPolicy`; no asumir que todos los ajustes de teléfono corresponden a tablet.

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| AJU-01 | P0 / G / UI | G6 | APROBADO (`C12`) | Sin valor explícito ni acuerdo previo en T; P establece un tema portable y sincroniza. | La clave nueva llega a T, sin requerir una copia fechada ni alterar ajustes excluidos. |
| AJU-02 | P0 / G / UI | G6 | APROBADO (`C12`) | Con tema acordado en ambos, T lo cambia; S(T→P). | Cambio remoto respecto del acuerdo se aplica y el nuevo acuerdo sobrevive al reinicio. |
| AJU-03 | P1 / G / UI | G6 | APROBADO (`C12`) | Offline P cambia tema y T otra clave portable independiente. | Ambas modificaciones se combinan sin conflicto entre claves diferentes. |
| AJU-04 | P0 / G / UI | G6 | APROBADO (`C12`) | Offline ambos cambian la misma clave acordada a valores diferentes. Revisar, elegir y sincronizar. | Revisión explícita; no sobrescribe por reloj ni por ser P emisor. Elección converge en ambos. |
| AJU-05 | P1 / G / UI | G6 | APROBADO (`C12`) | Offline ambos cambian la misma clave al mismo valor; repetir sync y reinicio. | Acuerdo sin conflicto ni republicación continua. |
| AJU-06 | P0 / G / UI+INT | G6 | APROBADO (`C12` UI + JVM-INT) | Quitar una clave explícita con acuerdo previo mediante flujo admitido; probar remoto sin esa clave pero sin tombstone. | Borrado explícito puede propagarse con la base acordada; ausencia remota por sí sola no borra el valor nuevo local. Inspeccionar componentes/tombstones. |
| AJU-07 | P0 / G / UI+INT | G6 | APROBADO (`C12` UI + JVM-INT) | T sin acuerdo previo recibe tombstone de una clave que tiene localmente. Cancelar y luego revisar. | Requiere revisión; cancelar conserva su valor, aceptar aplica la decisión indicada. |
| AJU-08 | P0 / G / UI | G6 | APROBADO (`C12`) | Configurar distinto visor, reproductor y TorrServer en P/T; sincronizar ajustes y descargar backup de nube generado. | Permanecen locales; no viajan en ajustes automáticos ni backups compartidos de nube. El backup manual local se prueba aparte. |
| AJU-09 | P0 / G / UI+INT | G6 | APROBADO (`C12` UI + JVM-INT) | Configurar biometría, timeout, capturas y notificaciones diferentes; recibir además una referencia antigua excluida. | Sync automático no cambia seguridad local, incluso ante valores/tombstones antiguos. No publica esas claves como ajustes públicos. |
| AJU-10 | P0 / G / UI+INT | G6 | APROBADO (`C12` UI + JVM-INT) | Cambiar estado interno, rutas locales y credenciales; ejecutar Sync y revisar componentes autorizados. | appState, firmas confiables, rutas y secretos no se filtran al flujo público; permisos de ajustes privados son independientes y explícitos. |
| AJU-11 | P0 / AM / UI+INT | G6 | APROBADO (`C12` UI + JVM-INT) | Aplicar filtro de categorías con IDs distintos en P/T; entregar ajuste antes de que T tenga la categoría asociada. | Traduce por referencia portable; espera la referencia faltante sin aplicar un ID local ajeno. Funciona después de incorporar/asociar. |
| AJU-12 | P1 / G / UI | G6 | APROBADO (`C12`) | Agregar repositorio de extensiones en P; revisar recepción en T. Editar/eliminar concurrentemente en ambos. | Flujo portable/revisión de repositorios; conflicto no sobrescribe silenciosamente. Recibir URL no instala ni confía APK. |
| AJU-13 | P0 / G / UI+INT | G6 | APROBADO (`C12` JVM-INT) | Pausar T entre descarga y aplicación de un ajuste; P publica un descriptor nuevo de esa misma referencia. Reanudar; repetir editando localmente T antes del reintento. | Relee el descriptor relevante y recaptura el valor local; solo aplica el actual. Edición local divergente convierte aplicación automática en revisión, sin pisarla con el payload antiguo. |
| AJU-14 | P1 / G / INT | G6 | APROBADO (`C12` JVM-INT) | Pausar lectura de un ajuste; cambiar solo progreso manga para mover el head global, conservando descriptor, scopes y permisos del ajuste. | El cambio global ajeno no invalida un ajuste sin cambios. En variante con cambios relevantes continuos, termina el pase tras tres intentos con retryPending, sin éxito falso ni bucle ilimitado. |
| AJU-15 | P0 / G / UI+INT | G6 | APROBADO (`C12` JVM-INT) | Publicar varias referencias con bases capturadas; cambiar una desde el otro dispositivo antes del commit. Probar además ACK con referencia/hash/revisión incorrectos y cierre tras commit antes del checkpoint local. | Conflicto CAS no confirma parcialmente ese lote ni refresca su base conflictiva para sobrescribirla. El cliente puede dividir/revisar y confirmar otros lotes válidos. ACK inválido no avanza baseline; reinicio recupera intención durable sin duplicar commit. |

## 7. Historial y privacidad

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| PRI-01 | P1 / AM / UI+INT | G5 | APROBADO (`C10`–`C12`) | Crear actividad en P y recibir en T; reenviar checkpoints/reintentar. | Historial elegible compartido sin multiplicar sesiones por cada checkpoint. Fechas no se usan para resolver progreso. |
| PRI-02 | P0 / AM / UI+INT | G5 | APROBADO (`C11`) | T offline con actividad vieja; P borra historial y confirma barrera; reconectar T con su hora adelantada. | La actividad que no conocía la barrera queda excluida aunque tenga timestamp posterior. Progreso no se borra por inferencia. |
| PRI-03 | P0 / AM / UI | G5 | APROBADO (`C11`) | T recibe todas las barreras, abre sesión nueva y genera actividad nueva. | La actividad nueva es elegible; no revive la sesión ni checkpoints anteriores al borrado. |
| PRI-04 | P0 / AM / UI+INT | G5 | APROBADO (`C12`) | Ambos borran historial offline; producir actividad que conoce solo una barrera y luego otra que conoce ambas. | Primera actividad excluida; solo la que observa todas las barreras puede reaparecer legítimamente. |
| PRI-05 | P0 / AM / UI+INT | G5 | APROBADO (`C12`) | F4; leer/ver/marcar en fuente privada/incógnito y Local; comparar UI pública y publicación. | No se publican identidades/progreso/actividad excluidos ni se exponen por rutas públicas. Probar Local y privacidad por separado; no son la misma política. |
| PRI-06 | P0 / AM / UI+INT | G5 | APROBADO (`C12`) | Mientras P recibe datos, aplicar restricción de privacidad desde T y reconectar P con trabajo pendiente. | Los fences se revalidan; datos restringidos no se restauran por respuestas antiguas, snapshots ni outbox de generación anterior. |
| PRI-07 | P0 / G / UI+INT | G5 | EXCLUIDA (alcance 1 cuenta) | Cerrar sesión en P con pendientes; entrar con otra cuenta dedicada y volver a la original. | Sin envío cruzado ni mezcla de biblioteca, componentes, historial o cursores. Conservar/revisar pendientes según autoridad de cada cuenta. *(Excluida en alcance de 1 cuenta Cognito por autorización explícita del usuario).* |

## 8. Red, durabilidad y trabajo en segundo plano

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| RED-01 | P0 / AM / UI | G3 | PARCIAL (`C5` captura-lista; frío BLOQUEADO) | F2 con captura local lista; ambos offline: P avanza/marca y T cambia otra obra. Navegar antes de reconectar. Repetir arrancando en frío con índice aún no preparado. | Lectura local no espera HTTP. Con captura lista las escrituras son durables y convergen; durante preparación, las acciones que requieren observación pueden quedar protegidas temporalmente, sin fallback legacy ni éxito falso. |
| RED-02 | P0 / AM / INT | G9 | APROBADO (`C15` JVM-INT + `local-staging` `.dev`) | Cortar red después del commit servidor y antes de que P reciba respuesta de publicación. Reintentar mismos bytes. | Una confirmación lógica; no duplica operaciones/actividad ni elimina pendientes sin verificar confirmación. |
| RED-03 | P0 / AM / INT | G9 | APROBADO (`C15` JVM-INT + `local-staging` `.dev`) | Interrumpir T antes del commit SQLite de entrega y después del commit pero antes del ACK. Reiniciar/reintentar cada variante. | No hay ACK anterior a persistencia ni pérdida; replay idempotente tras commit y cursor/ACK recuperables. |
| RED-04 | P0 / AM / UI+INT | G3 | APROBADO (`C5`) | Aplicar ráfaga de avances/bookmarks, cerrar proceso tras commit local y reiniciar AVD antes de enviar. | Cola y estado sobreviven. Volver a verificar serial/paquete/fixtures; no reutilizar PID ni handles antiguos. |
| RED-05 | P1 / G / INT | G9 | APROBADO (`C15` + `local-staging` `.dev`) | Simular timeout, 429/Retry-After y 5xx recuperables durante publicación/descarga. | Backoff respetado, sin bucle de un segundo ni descarte de outbox; recuperación eventual. Medir peticiones y tiempos. |
| RED-06 | P0 / G / UI+INT | G9 | APROBADO (`local-staging` `.dev`) | Expirar access token manteniendo refresh válido; después ensayar refresh inválido/revocación. | Renovación válida automática; credencial inválida requiere flujo explícito. Biblioteca y pendientes locales no se pierden. |
| RED-07 | P0 / G / INT | G9 | APROBADO (`local-staging` `.dev` `055211e6…`) | Devolver un 403 de permiso sin invalidar refresh; repetir con revocación real de familia. | El 403 aislado no fuerza logout genérico ni reintento infinito; revocación sigue su ruta. No conceder permisos por reautenticar. |
| RED-08 | P1 / AM / UI+INT | G9 | APROBADO (`C15` + JVM-INT) | Dejar app en fondo, aplicar constraints de batería/red y permitir ejecución de coordinador/WorkManager. | Reanuda cuando corresponda, sin trabajos duplicados ni bloqueo de UI. Registrar qué scheduler ejecutó cada flujo; no inferir puntualidad. |
| RED-09 | P0 / AM / INT | G9 | APROBADO (`C15` + `local-staging` `.dev`) | Entregar respuesta antigua mientras hay una escritura local posterior pendiente. | La reducción incluye la intención local durable; la respuesta no reemplaza el estado por snapshot remoto atrasado. |
| RED-10 | P1 / AM / INT | G9 | APROBADO (`C15` + `local-staging` `.dev`) | Cuenta al día sin pendientes: probar con y sin `delivery-status-v1`; después crear cambio remoto y repetir. | El atajo `caughtUp` solo vale para el corte observado. No omite datos nuevos ni equivale a ACK; fallback compatible sin capacidad. |
| RED-11 | P0 / AM / INT | G9 | APROBADO (`local-staging` `.dev`) | En entorno controlado una pila anuncia manual-review-required al abrir; repetir entrando a revisión durante entrega. La otra pila tiene delta válido. Invertir anime/manga. | La pila bloqueada conserva biblioteca/pending y no lee payload ni hace append/ACK indebido. La otra sigue intercambiando sin invalidar cuenta/admisión global. No basta dejar una biblioteca vacía para acreditar este aislamiento. |
| RED-12 | P0 / AM / INT | G9 | APROBADO (`C15` JVM-INT + `local-staging` `.dev`) | Alterar por separado operationHash, wireBase64 o metadatos de confirmación en una entrega; después probar respuesta append con prefijo confirmado y sufijo pendiente, incluyendo remainingError. | Entrega inválida no llega a SQLite ni genera ACK/cursor nuevo. En append se conserva solo el prefijo realmente confirmado y se reanuda el sufijo; no se interpreta HTTP exitoso como confirmación de todo el lote. |

## 9. Catálogo disperso, migración y extensiones

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| CAT-01 | P1 / AM / UI+INT | G10 | APROBADO (`local-staging` `.dev` F5 250 hijos) | F5; abrir/refrescar catálogo con muchos hijos intactos y después modificar un solo hijo. | Refresco no fabrica estado personal explícito para todo el catálogo; el primer cambio admite identidad/estado necesarios y llega a T. Contar eventos/bytes sin imponer un número mágico. |
| CAT-02 | P0 / AM / UI+INT | G7 | APROBADO (`C12` UI + JVM-INT) | T recibe estado personal para un hijo que su extensión aún no tiene en catálogo; luego actualizar fuente. | Estado disperso se conserva y se enlaza al hijo correcto cuando aparece, sin perder false/reset ni crear duplicados. |
| CAT-03 | P0 / AM / UI+INT | G2 | APROBADO (UI `C3`; INT `C4-HOOK`) | Elegir hijo intacto sin binding personal: abrir solo ficha/sesión sin leer ni reproducir y comparar journal/outbox. Para emitir false por UI, seleccionarlo junto a un hijo leído/visto y desmarcar el lote; aislar la evidencia del intacto. En variante INT, fallar su primera escritura de outbox y reintentar tras reinicio. | Apertura de catálogo no lo admite ni fabrica estado. La primera intención false se guarda y publica aunque coincida con default. Declaración/binding/estado local/outbox son atómicos por hijo; fallo revierte ese hijo, sin prometer atomicidad de toda la selección. |
| CAT-04 | P0 / AM / UI+INT | G7 | APROBADO (`C15`/`C19` `controlled-source`) | Retirar temporalmente un hijo del catálogo de T por refresh controlado; reiniciar, recibir cambio causal más nuevo de P y volver a ofrecer la misma identidad. Repetir con borrado de historial mientras el hijo falta. | Estado personal separado del catálogo sobrevive; al retornar proyecta estado causal actual, no la copia archivada. El historial borrado no revive y no se republica un catálogo intacto para rehidratar. |
| CAT-05 | P0 / AM / UI+INT | G7 | APROBADO (`C15` `controlled-source`) | Con lector/reproductor activo sobre un hijo, refrescar fuente retirándolo; guardar checkpoint y cerrar la sesión. Probar con hijo previamente admitido e intacto. | La retirada física espera a la sesión activa; checkpoint sigue siendo durable y llega al otro dispositivo. Cerrar permite retirar fila sin perder su estado personal ni atribuirlo al hijo sustituto. |
| MIG-01 | P0 / AM / UI | G7 | APROBADO (`C12`) | Migrar X de fuente A a B mediante parejas revisadas; T sigue offline en A y envía progreso nuevo de un hijo asociado. | Relación confirmada reconcilia estado causal sin reescribir eventos antiguos; intención propia del destino se conserva o requiere revisión. |
| MIG-02 | P0 / AM / UI | G7 | APROBADO (`C12`) | Migrar con destino ya progresado, parejas incompletas e hijos de mismo número pero distinto localizador; decidir posición parcial. | No infiere parejas por número ni copia páginas/ms entre ediciones incompatibles; no pierde estado no asociado. Decisión de posición explícita. |
| MIG-03 | P0 / AM / INT | G7 | APROBADO (`C12` JVM-INT) | Interrumpir preparación/páginas/commit de migración y respuesta final; reiniciar y reintentar. | Publicación inmutable, visible completa solo tras commit; cursor de migración separado y durable; digest verificado antes de avanzar. |
| MIG-04 | P0 / AM / UI+INT | G7 | APROBADO (`C12` UI + JVM-INT) | Probar reemplazar frente a conservar ambas; cadena A→B→C, bifurcación/ciclo y retiro explícito de ruta. | Copiar no establece seguimiento permanente. Topología inválida requiere rechazo/revisión; retiro no borra progreso ni se reactiva por reintentar commit. |
| MIG-05 | P0 / AM / INT | G7 | APROBADO (`C12` JVM-INT) | Corromper hash de página o entregar corte de migraciones posterior al migrationHead anunciado. Repetir con backend compatible anterior sin ninguna capacidad migration-continuity y publicación ordinaria pendiente. | No instala manifest incompleto ni avanza cursor con hash/corte inválido. Sin capacidad conserva migración pendiente localmente y permite Sync ordinario, sin llamadas migrations ni relación presentada como compartida. Ausencia de v2 solamente no equivale a ausencia de migraciones: un servidor v1 puede admitir su flujo anterior sin retiros v2. |
| EXT-01 | P0 / G / UI+INT | G8 | APROBADO (`C12` UI + JVM-INT) | Sin permiso `EXTENSION_APKS`, intentar publicación automática; habilitarlo explícitamente y compartir APK público desde P. | Sin permiso no publica; con permiso aparece como instalación disponible en T. No instala, concede confianza ni bloquea Core automáticamente. |
| EXT-02 | P1 / G / UI | G8 | APROBADO (`C12`) | Publicar actualización; T ve mismo paquete por repo y cuenta. Revisar e instalar por método configurado. | Una actualización por paquete; hash/firma/compatibilidad verificados antes de cargar código. Versión antigua no sustituye una nueva. |
| EXT-03 | P0 / G / UI+INT | G8 | APROBADO (`C12` UI + JVM-INT) | Publicar extensión en incógnito y otra con método de instalación privada. Después desinstalar una compartida localmente. | Incógnito no elegible; instalación privada no equivale a incógnito. Desinstalar en T no retira automáticamente el APK de la cuenta. |
| EXT-04 | P0 / G / UI+INT | G8 | APROBADO (`C12` UI + JVM-INT) | Retirar APK explícitamente o revocar permiso mientras P está offline con subida pendiente; reconectar. | Generación vieja no republica/revive APK. Volver a compartir exige acción y generación nuevas; Core sigue funcionando. |

## 10. Cruces con backup y recuperación de biblioteca

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| BAK-01 | P0 / AM / UI | G8 | APROBADO (`C15`) | P/nube con F2; T vacío recupera biblioteca mediante Sync actual, sin seleccionar copia fechada. | Recupera estado actual y controles vigentes; no requiere `.tachibk` ni revierte cuenta a una fecha. |
| BAK-02 | P0 / AM / UI | G8 | APROBADO (`C14`) | Crear backup anterior, avanzar/quitar favoritos después y restaurar en T con Sync activo; cancelar y luego aceptar selección revisada. | Cancelar no publica; decisiones aceptadas pueden propagarse como operaciones nuevas. No hay rollback global ni aislamiento local prometido. |
| BAK-03 | P0 / AM / UI+INT | G8 | APROBADO (`C14` UI + `C12` JVM-INT) | Restaurar copia anterior a borrado de historial/restricción de privacidad/retiro de extensión. | No deshace controles posteriores ni republica artefactos de generación retirada; recuperación de historial exige revisión explícita vigente. |
| BAK-04 | P1 / G / UI | G8 | APROBADO (`C12`) | Crear backup manual local con ajustes de visor/reproductor y backup compartido de nube; revisar ambos antes de restaurar. | Manual local puede conservar ajustes de dispositivo; nube los excluye. Seguridad de dispositivo sigue política de backup explícito y revisión, distinta de Sync automático. |
| BAK-05 | P1 / G / UI+INT | G8 | APROBADO (`C13` UI + `C12` JVM-INT) | Activar backup automático en P, dejar T receptor; cambiar red/batería y observar scheduler. | Intervalo por dispositivo y constraints Android; servidor no genera solo el archivo con ambos apagados. Backup y progreso no se bloquean entre sí. |
| BAK-06 | P0 / AM / UI+INT | G8 | APROBADO (`local-staging` `.dev`) | Cambiar generación de recuperación en entorno controlado con operaciones locales pendientes. | Writer/cursor viejos no se aceptan como actuales; conserva biblioteca local y exige reincorporación revisada. No simularlo editando Mongo para abrir el gate. |

## 11. Rendimiento y experiencia en Pixel/tablet

| ID | Prioridad / pila / vía | Grupo | Estado registrado | Base y pasos | Resultado esperado / evidencia adicional a E |
| --- | --- | --- | --- | --- | --- |
| UX-01 | P1 / AM / UI+INT | G10 | PENDIENTE | F5; arranque frío, índice existente y reconstrucción de datos derivados controlada. Abrir biblioteca/categorías/ficha con red sana, offline y HTTP lento. | Datos locales se muestran sin esperar HTTP; registrar por separado primer contenido, acciones disponibles, índice y ficha. Los guards pueden posponer acciones mientras se prepara su observación. Sin ANR ni bloqueo prolongado SQLite; medir límite observado sin inventar SLA. |
| UX-02 | P1 / AM / UI | G3 | INCOMPLETO (16/24 `C8`; Review 0/8 diferida) | En T usar horizontal/vertical y vista amplia; abrir revisión/progreso/ajustes durante recepción. Repetir en Pixel. | Acciones y alternativas accesibles, sin recortes ni pérdida de selección; rotación no confirma ni duplica decisiones. *(Settings 8/8 y Progress 8/8 aprobados en `C8`; Review 0/8 diferida por decisión del usuario al cerrar G3).* |
| UX-03 | P2 / AM / INT | G10 | PENDIENTE | F5 grande: bootstrap y delta de un único cambio; registrar páginas, bytes, eventos, CPU/memoria y duración. | Paginación completa sin saltos/duplicados; delta proporcional al trabajo afectado. Comparar ambos dispositivos y medir, sin trasladar tiempos de campañas antiguas. |
| UX-04 | P1 / G / UI+INT | G10 | PENDIENTE | Contrastar estados UI: vacío, pendiente offline, subiendo, recibiendo, revisión y error recuperable. | Ninguno se presenta como éxito completo mientras hay trabajo/conflictos; error de ajustes/extensiones distinguible de progreso Core. |

---

## Fuentes para mantener los resultados esperados

Además del contrato del servidor y la [guía del cliente](sync-v3-client.md), estas fuentes en
Aniyomi respaldan los oráculos de la matriz:

- [Vectores de convergencia](../domain/src/test/java/aniyomi/domain/sync/causal/ConvergenceVectorsTest.kt):
  avances, retrocesos, continuación, decisiones, resets, favoritos y barreras de historial.
- [Organización](../domain/src/test/java/aniyomi/domain/sync/causal/OrganizationTest.kt):
  categorías, membresías vacías, asociación y temporadas.
- [Decisiones de contenido](../domain/src/main/java/aniyomi/domain/sync/causal/ContentDecision.kt):
  revisión con contexto limitado y caducidad de autoridad.
- [Sesión de contenido](../domain/src/main/java/aniyomi/domain/sync/causal/ContentSession.kt):
  checkpoints, retrocesos explícitos y campos independientes.
- [Política de ajustes](../app/src/main/java/eu/kanade/tachiyomi/data/backup/cloud/CloudSettingsSync.kt),
  [exclusiones de visor/reproductor](../app/src/main/java/eu/kanade/tachiyomi/data/backup/cloud/DevicePlaybackSettings.kt)
  y [casos de ajustes](../app/src/test/java/eu/kanade/tachiyomi/data/backup/CloudSettingsSyncTest.kt):
  comparación contra acuerdo, borrados, privacidad y referencias portables de categorías.
- [Acciones manga](../app/src/main/java/eu/kanade/tachiyomi/ui/entries/manga/MangaScreenModel.kt)
  y [anime](../app/src/main/java/eu/kanade/tachiyomi/ui/entries/anime/AnimeScreenModel.kt):
  desmarcar desde ficha también reposiciona a cero; no es un reset de ciclo.
- [Guard de ajustes](../app/src/test/java/eu/kanade/tachiyomi/sync/v3/LatteSettingsReadGuardTest.kt),
  [publicación de componentes](../app/src/test/java/eu/kanade/tachiyomi/sync/v3/LatteComponentPublicationTest.kt)
  y [aislamiento de revisión](../app/src/test/java/eu/kanade/tachiyomi/sync/v3/LatteStackReviewIsolationTest.kt):
  revalidación del corte, baseline durable y bloqueo por pila.
- [Admisión dispersa](../data/src/test/java/aniyomi/data/sync/causal/SparseContentAdmissionTest.kt)
  y [estado sin catálogo](../data/src/test/java/aniyomi/data/sync/causal/DetachedCatalogPersonalStateTest.kt):
  false explícito, primer cambio atómico, retirada/retorno y sesiones activas.
- [Entregas verificadas](../app/src/test/java/eu/kanade/tachiyomi/sync/v3/LatteSyncProgressIntegrationTest.kt)
  y [transferencia de migraciones](../app/src/test/java/eu/kanade/tachiyomi/sync/v3/LatteMigrationTransferTest.kt):
  hashes, prefijos confirmados y cursor independiente.
