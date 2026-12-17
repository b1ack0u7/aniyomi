# Experimento de ejecución de la matriz Sync por rondas

Guía optativa para continuar cualquier grupo `G[X]` de la matriz. El usuario elige
el grupo al invocarla; este documento no inicia una campaña por sí solo.

## Activación y alcance de las excepciones

Invocación sugerida en el chat de ejecución:

```text
Continúa G[X] siguiendo docs/sync-matrix-workflow-experiment.md.
Autorizo sus excepciones de organización y validación a AGENTS.md para esta ejecución,
incluida la delegación y selección de modelos descritas. Reconcilia el estado existente
y continúa el grupo indicado por rondas. No avances a otro grupo automáticamente.
```

Al activarse por instrucción del usuario, esta guía prevalece sobre instrucciones
contradictorias de los `AGENTS.md` aplicables únicamente en organización de agentes,
documentación operativa y frecuencia de validación local. No cambia instrucciones
de sistema o desarrollador, permisos de herramientas ni requisitos de CI/release.

Excepciones y decisiones concretas:

- El principal coordina y ejecuta todo Gradle; Android concentra ADB, exports y
  oráculos. No se exige un agente adicional para cada revisión, join o aceptación.
- Para iteraciones de arreglos que crucen módulos se permiten primero tests dirigidos.
  `spotlessCheck` y `testReleaseUnitTest` completos se ejecutan al cerrar el candidato,
  antes de instalarlo para aceptación Android. Un fallo obliga a corregir y repetir
  las comprobaciones afectadas; no existe un límite artificial de una ejecución.
- El estado operativo vivo se mantiene en un JSON realmente compacto (`< 25 KB`) y el
  histórico de rondas/hashes va aparte en un JSONL append-only. No se crean nuevos
  `HANDOFF.md`, `STATE.md`, `CURRENT.md` ni documentos de join por micro-paso.
  Los contratos de la matriz y la evidencia necesaria siguen siendo obligatorios.
- El nivel de evidencia y de instrumentación debe ser proporcional al tipo de fila:
  las filas puramente UI (`UX-*`) agrupan gestos por bloque con cortes de BD al inicio
  y cierre, sin volcar bases SQLite completas en cada micro-paso ni construir proyectos
  paralelos de harness.
- El ejecutor Android se conserva durante un bloque completo y no se destruye ni recrea
  tras abortos de preflight o ajustes triviales de scripts.
- Se conserva la rama actual de la campaña aunque no sea `dev`, junto con su índice
  y cambios locales. No se cambia de rama para adoptar este experimento.

El resto de las reglas del repositorio sigue vigente: identidad del fork,
compatibilidad, anime/manga, protección de datos, trazabilidad del APK, limpieza
de procesos y ausencia de commits/publicación sin autorización. Una instrucción
posterior del usuario puede acotar o desactivar el experimento.

## Modelos y responsabilidades

| Papel | Modelo solicitado | Razonamiento | Responsabilidad |
| --- | --- | --- | --- |
| Principal | `gpt-6.1-sol` | `medium` | Plan, estado, decisiones, Gradle y candidatos |
| Android por bloque | `gpt-6.1-sol` | `medium` | Dispositivos, UI, harness, exports y oráculos |
| Correcciones bajo demanda | `gpt-6.1-sol` | `high` | Diagnóstico, fixes y tests de regresión |

Configurar el modelo del chat principal en la interfaz antes de empezar. Leer esta
guía no cambia automáticamente el modelo del chat. Cuando la herramienta lo permita,
crear los subagentes con `fork_turns: "none"`, el modelo y razonamiento de la tabla,
y un encargo autocontenido. No usar una copia de todo el historial como contexto.
Si una selección no está disponible, informar de la limitación y solicitar una
alternativa antes de sustituirla. No simular el modelo solicitado.

### Cambio de modelo Android con aprobación del usuario

`gpt-6.1-sol` con razonamiento `medium` es la opción predeterminada para el papel
Android. Si se considera cambiar de modelo o nivel de razonamiento (por ejemplo, a
`gpt-6.1-sol` `high` o `gpt-6.1-terra` `high`), el principal debe resumir el motivo
y su impacto, y preguntar al usuario si autoriza la sustitución y para qué alcance
(bloque o resto del grupo). No sustituir por iniciativa propia ni interpretar el
silencio como aprobación.

Si el usuario aprueba, cerrar las operaciones pendientes del ejecutor anterior y
crear un ejecutor nuevo con el modelo autorizado y contexto mínimo. Conservar las
mismas responsabilidades, permisos, criterios de aceptación y evidencia; registrar
el cambio y su alcance en el estado de campaña. Al vencer ese alcance, volver a
`gpt-6.1-sol` `medium` o pedir una ampliación si sigue justificada, sin solicitar
de nuevo una autorización que aún esté vigente.

Hay un solo ejecutor Android activo por campaña y un fixer cuando se necesite.
No crear subagentes adicionales ni chats nuevos para estos subtasks. Conservar el mismo
ejecutor Android mientras trabaje el mismo bloque o tras abortos tempranos de preflight
o ajustes menores de scripts; rotarlo solo al cerrar una ronda productiva completa, al
cambiar de bloque grande o cuando su contexto crezca demasiado. Si existe una operación
pendiente, cerrarla antes de transferir la propiedad.

El principal no opera ADB ni consume dumps completos de rutina. Puede leer evidencia
acotada cuando una discrepancia requiera una decisión. El fixer prioriza diagnóstico,
fixes de producto y tests de regresión; no ejecuta Gradle ni opera dispositivos, entrega
tests y comandos al principal y pide reproducciones al dueño Android. Puede aplicar
correcciones puntuales de harness, pero **no** debe convertirse en un desarrollador
continuo de infraestructura (proxies nuevos, observers JDI/DEX, copias versionadas del
runner) sin aprobación explícita del usuario. Puede coincidir con pruebas independientes
si no modifica archivos que el ejecutor esté usando. Antes de compilar se congela la
edición de producto. No ejecutar Gradle ni autoformato mientras el fixer edita archivos
de entrada del build. El principal espera una entrega explícita del fixer antes de
validar y le devuelve la propiedad de edición si hace falta otra iteración.

## Arranque independiente del grupo

1. Inspeccionar el checkout y los `AGENTS.md` aplicables de ambos repositorios antes
   de escribir. Preservar cambios existentes y no iniciar builds por adoptar la guía.
2. Leer la [matriz](sync-test-matrix.md) (que consolida filas, estrategia y
   precondiciones) y el último estado
   relevante del grupo solicitado. No inferir pendientes ni candidato desde esta guía.
   Usar búsquedas y rangos para extraer reglas comunes, filas del grupo, variantes y
   dependencias aplicables; no volcar documentos completos por defecto. Una vez
   reconciliado el JSON, consultar handoffs históricos solo ante dudas concretas.
3. Reconciliar discrepancias entre matriz, checkpoints y aceptaciones consultando
   los resultados y manifiestos necesarios. Conservar correcciones e historia;
   no aprobar filas por escoger el archivo más reciente.
4. Identificar candidato exacto, fixtures, dispositivos, backend, harness existente
   y bloqueos. El principal lee registros host; Android verifica el estado vivo.
5. Elegir 3–6 filas compatibles o una ronda menor por complejidad. Incluir todas
   sus pilas y variantes pendientes. Preparaciones de otros grupos no cuentan como
   aceptación de esos grupos ni autorizan ampliar la campaña.
   Registrar para cada fixture su preparación y vía de recuperación autorizada,
   si existe. Si no hay recuperación segura, explicitarlo y elegir casos que no
   dependan de ella; no exigir crear infraestructura nueva para toda la campaña.

Primera entrega breve: grupo, candidato, estado reconciliado, ronda y carencias
concretas. Continuar el trabajo autorizado sin pedir aprobación de cada micro-paso.

## Ciclo de una ronda

1. El principal entrega al ejecutor las filas, criterios, candidato y rutas de
   scripts/estado/evidencia. Incluye instrucciones aplicables y límites de operación.
2. Android verifica seriales explícitos, paquete instalado, hash/firma, fixtures y
   precondiciones. Registra modelo, Android/API y ABI; página si aplica lo nativo.
   Tras reinicio, reinstalación o reconexión, vuelve a comprobar identidad y fixtures.
3. Ejecuta gestos y oráculos con scripts reutilizables. Guarda los datos pesados
   en disco y devuelve únicamente resultados compactos y diferencias relevantes.
4. Ante un fallo clasifica producto, harness o entorno. Continúa otras filas solo
   si mantienen precondiciones independientes. Detiene el flujo afectado ante
   pérdida de datos, privacidad, contaminación o pérdida de confianza en el harness.
5. Para fallos de producto confirmados, el principal encarga al fixer la causa,
   fila/variante, diferencias y rutas acotadas. Agrupa fixes compatibles; no espera
   al fin de ronda si hacerlo compromete seguridad o impide las demás pruebas.
6. El fixer evalúa anime y manga, implementa el arreglo y cobertura dirigida cuando
   corresponda. Devuelve causa, archivos, riesgos, comandos y retests propuestos.
   El principal ejecuta los tests dirigidos durante la iteración.
7. Al cerrar los fixes, el principal revisa el diff y mapa de impacto, ejecuta
   formato/suite completa y genera un candidato con la variante y paquete de la
   campaña. No asumir `assembleDebug`: comprobar la configuración real del checkout.
   Registrar fuente exacta y cambios locales, configuración, APK, SHA-256 y firma.
   Recuperar del manifiesto/comando previo los init scripts o propiedades usados
   para aislar el paquete. Comprobar el application ID del APK antes de instalar;
   una campaña `.debug` no autoriza reemplazar ni operar la instalación `.dev`.
8. El principal limpia Gradle con el mismo user home y verifica procesos propios
   sobrantes según `AGENTS.md`, también después de fallos o cancelaciones.
9. Android instala únicamente el candidato validado, comprueba preservación y
   ejecuta retests más regresiones de impacto. No transfiere toda la cobertura
   histórica por un smoke. Sin cambios que requieran APK, reutiliza el candidato.
10. El principal integra resultados en el estado y la matriz y prepara la siguiente
    ronda del mismo grupo. Cierra al completar el alcance o informa del bloqueo real.

## Harness, oráculos y evidencia

Reutilizar scripts existentes antes de escribir otros. Consolidar solo las piezas
necesarias para las filas actuales, sin convertir todo el harness en un proyecto previo.
Mantener separado el diagnóstico del producto de un fallo del runner.

### Límite duro de harness (circuit breaker)

- **Máximo 2 rondas o 2 parches consecutivos de harness/entorno sin avance normativo**
  en el mismo bloque. Si se alcanza ese límite sin un defecto de producto confirmado,
  **detener el parcheo automático**, reportar causa y coste acumulado al usuario, y
  proponer una simplificación del mecanismo de prueba antes de continuar.
- **Editar scripts *in-place*, no clonar versiones `v1..vN`:** corregir el script activo
  en su sitio y registrar su `sha256` en el resultado del caso. Prohibido duplicar
  carpetas completas del runner con diffs, manifiestos y esquemas cerrados nuevos por
  cada ajuste menor.
- **No hacer rondas completas «quietas sin crédito» tras micro-parches:** si solo cambió
  una ruta, `cwd`, `mkdir`, comprobación de `stdout`, timeout o selector, verificar la
  condición puntual y ejecutar directamente el caso normativo. Reservar la validación
  con caso conocido + diferencia deliberada para cambios reales en la lógica del
  **oráculo de aceptación**.
- **Preferir mecanismos simples para ventanas de recepción:** si una prueba necesita
  observar UI durante recepción y el sync normal termina demasiado rápido, preferir un
  retardo controlado simple (proxy ligero o parámetro de prueba) frente a combinar
  JDWP/JDI + helpers DEX + proxy TLS custom + esquemas rígidos por micro-gesto. Escalar
  al usuario antes de introducir instrumentación compleja nueva.

### Reglas de ejecución y evidencia

- Usar selectores estables y sondeos con condición y timeout. Un timeout informa
  qué condición faltó; no implica por sí solo un defecto de producto.
- Ante un selector fallido o una espera agotada, permitir como máximo dos intentos
  del flujo automático (el inicial y un reintento seguro). El sondeo dentro del
  timeout no cuenta como otro intento. No repetir acciones con efectos sin comprobar
  qué ocurrió: si la repetición altera el caso, detenerse tras el primer fallo.
  Agotado el límite, guardar captura, XML y log acotado cuando estén disponibles;
  marcar `INCOMPLETE` por causa incierta/harness, `BLOCKED` por recurso ausente,
  o `FAIL` solo con evidencia de producto. Devolver el control al principal.
  Solo reabrir con una hipótesis o corrección concreta y un nuevo intento registrado;
  no reiniciar el contador para insistir en el mismo flujo sin cambios.
- Adaptar scripts de forma acotada tras diagnosticar el fallo. Si hace falta una
  capacidad nueva o una reescritura, reportarla al principal para planificarla;
  evitar cadenas de scripts ad hoc como rescate de navegación.
- Validar los oráculos de aceptación nuevos o cuya lógica de veredicto cambie con un
  caso conocido y una diferencia deliberada que deban rechazar. Revisarlos al cambiar
  contratos o detectar anomalías.
- Nunca producir `PASS` con exports incompletos, selectores fallidos, ACK insuficiente
  o evidencia ausente. Usar `INCOMPLETE` o `BLOCKED` y explicar la causa.
- Las comprobaciones deterministas corren localmente. No requieren revisión por
  otro agente en cada verde. La validez del criterio de aceptación sí debe estar
  establecida; el script no define por sí solo qué demuestra el caso.
- Guardar evidencia proporcional al tipo de fila:
  - En filas de integridad de datos, sync, conflictos o recuperación, conservar cortes
    completos de inicio, cierre, fallo y puntos intermedios exigidos por el contrato
    (causalidad, atomicidad, lifecycle).
  - En filas puramente UI (`UX-*`), agrupar gestos compatibles de un bloque con **un
    corte completo de BD al inicio y otro al cierre** (más un corte adicional solo ante
    fallo real). Entre gestos intermedios registrar capturas/XML, ventana/rotación,
    ACK/outbox y contadores relevantes, sin volcar bases SQLite completas por cada
    micro-gesto.
- Encadenar casos solo conservando precondiciones, evidencia y veredicto propios.
  Compartir capturas o ventanas no duplica casos aprobados ni tiempo activo.
- Conservar evidencia histórica. No borrar operaciones, catálogos o bases para
  fabricar precondiciones; usar fixtures y procedimientos autorizados de validación.
  No escribir credenciales ni payloads privados en documentación versionada.

Si se contamina un fixture, conservar el diagnóstico y comparar el alcance con sus
precondiciones. Seguir con otro título/scope solo si cumple el contrato del caso y
se verifica su independencia; no sustituir identidades prescritas para conseguir
un verde. Aplicar únicamente la recuperación autorizada y volver a verificar el
fixture. Sin una vía segura, bloquear los casos dependientes y continuar los demás.
Un backup local o snapshot de AVD no implica restauración coordinada del backend,
writers, cursores y colas; no usarlo como reset genérico de Sync.

Para fallos de transporte, preferir mecanismos externos reutilizables cuando cubran
el punto requerido. Antes de usar un proxy comprobar ruta efectiva, TLS, confianza,
endpoint y posibilidad de aislar el tráfico de prueba. Un proxy no demuestra rollback
SQLite ni sustituye un fallo interno; un corte tras commit requiere evidencia de ese
commit. Registrar aparte simulaciones, loopback y validación real de Cognito/S3/sync.

## Estado compacto y propiedad de escritura

Usar `campaign-state.json` en la raíz local de la campaña, bajo `scripts/local/`, para
el **estado vivo actual** (objetivo `< 25 KB`), y un archivo append-only
`campaign-history.jsonl` junto a él para el log histórico de rondas cerradas, intentos
previos y hashes de versiones retiradas del harness. Así ningún agente necesita releer
decenas de kilobytes de historia en cada turno.

El principal es el único escritor de ambos archivos y actualiza `campaign-state.json`
mediante reemplazo atómico. Android escribe archivos independientes de resultado por
caso; ningún subagente escribe `campaign-state.json` ni `campaign-history.jsonl`. El
fixer edita solo su ámbito asignado. El principal integra los resultados de los
subagentes en el estado central. La matriz versionada resume resultados al cierre de
ronda o ante un cambio material de estado. No copiar evidencia pesada al JSON.

Escribir todos los campos de texto (`reason`, `next_action`, `issues`) en lenguaje
claro y con espacios normales. No comprimir texto pegando palabras sin espacios para
ahorrar caracteres: dificulta la lectura y provoca instrucciones ambiguas entre agentes.

El estado vivo contiene lo necesario para reanudar:

- Versión del esquema, grupo solicitado, ronda y fecha del corte.
- Candidato vigente (y mapa compacto de candidatos con cobertura activa), rutas y hashes.
- Revisión/hash del harness y oráculos **activos** (no el histórico de versiones retiradas).
- Dispositivos, alias de entorno/cuenta, fixture y referencias a sus verificaciones.
- Resultado vigente por fila, pila y variante, ligado al candidato y evidencia con hash
  (el detalle de intentos antiguos queda en `campaign-history.jsonl`).
- Fallos abiertos, clasificación, arreglos y retests pendientes; siguiente acción concreta.
- Estado agregado por fila, derivado de sus instancias requeridas.

Plantilla mínima de estructura (los valores `null` son datos pendientes, nunca
evidencia válida). Extender campos sin renombrarlos entre grupos; incrementar
`schema_version` si se cambia su significado. Las rutas son relativas a la raíz
de campaña; cada resultado completo enlaza sus registros detallados en disco.

```json
{
  "schema_version": 1,
  "group": "G[X]",
  "round": 1,
  "updated_at": null,
  "current_candidate": null,
  "candidates": {},
  "harness": {"manifest": null, "sha256": null},
  "environment": {"verification": null, "sha256": null},
  "fixtures": {},
  "required_instances": [],
  "results": [],
  "row_status": {},
  "issues": [],
  "pending_retests": [],
  "metrics": {},
  "next_action": null
}
```

Cada instancia requerida identifica `case`, `stack` y `variant`. Cada entrada de
`results` añade `candidate`, `status`, `evidence_path`, `evidence_sha256` y, si no
pasa, `reason`. Conservar intentos previos como entradas separadas con `attempt`
y fecha. `candidates` indexa ID a APK/hash/firma/manifiesto; `fixtures` indexa ID a
verificación y recuperación. `row_status` se deriva de los resultados aplicables
a las instancias requeridas, con el mapa de impacto y retests pendientes del
candidato actual; nunca se acepta solo porque exista algún `PASS` histórico.

Resultados: `PENDING`, `PASS`, `FAIL`, `BLOCKED`, `INCOMPLETE`.
Una fila solo es `PASS` cuando pasan todas sus instancias y variantes requeridas.
Los `PASS` históricos conservan su candidato; el mapa de impacto expresa qué falta
para aceptar el actual. Mantener aparte tests JVM, UI, instrumentación y nativo/filesystem.

Retorno del ejecutor, una entrada breve por instancia:

```text
caso | pila/variante | candidato | resultado
ACK P/T y outbox P/T: valores y scopes aplicables, o N/A con motivo
evidencia: ruta al resultado y hash
si no pasa: esperado → observado; clasificación; siguiente acción
```

No imprimir XML, SQL, payloads o logcat completos al chat. En fallos, incluir el
diff mínimo y las rutas de los logs acotados. No crear manifiestos o joins duplicados
cuando el registro de candidato/caso ya contiene esa información.

## Evaluación del experimento

Registrar por ronda en `campaign-history.jsonl` (y resumido en `metrics` del estado):
instancias intentadas/completadas, **rondas productivas vs rondas abortadas por
harness/entorno**, **tareas del fixer en producto vs harness**, llamadas de
agentes/herramientas si son observables, builds, tiempo de ejecución, preparación,
diagnóstico, Gradle y esperas, más archivos/bytes de evidencia nuevos. Separar tiempo
de pared de actividad simultánea; no sumar ventanas superpuestas. Cuando sean accesibles,
distinguir creaciones de subagentes, mensajes y turnos Android por instancia, además de
builds por grupo. No añadir conversaciones solo para medirlas ni inventar contadores que
las herramientas no exponen.

Registrar tokens/coste solo si existe una medición accesible. No inferir ahorro
porcentual del número de archivos ni atribuir coste cero al diseño del harness.
Comparar rondas de complejidad semejante e incluir el coste inicial de adaptación.
Evaluar ahorro junto con fallos de harness, repeticiones y calidad de la evidencia.

Al cerrar el grupo informar: aceptaciones y candidatos, fallos/bloqueos, límites de
cobertura, checks ejecutados/reutilizados/omitidos, limpieza y métricas disponibles.
No avanzar al siguiente grupo sin instrucción del usuario.
