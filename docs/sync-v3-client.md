# Latte Sync: integración Android

Aniyomi es el cliente Android de [Latte-backend](https://github.com/b1ack0u7/Latte-backend).
La fuente de documentación de la feature está allí:

- [Comportamiento de sync y backups](https://github.com/b1ack0u7/Latte-backend/blob/main/docs/sync.md).
- [Desarrollo local, pruebas y Rider](https://github.com/b1ack0u7/Latte-backend/blob/main/docs/development.md).
- [AWS, permisos, MongoDB, VPS y recuperación](https://github.com/b1ack0u7/Latte-backend/blob/main/docs/operations.md).
- [Contrato HTTP v3](https://github.com/b1ack0u7/Latte-backend/blob/main/docs/sync-v3.openapi.yaml).

Esta página conserva únicamente lo necesario para configurar y validar la app.
No duplicar aquí el protocolo, los procedimientos del servidor ni campañas de pruebas.

## Rider y configuración del APK

Las compilaciones normales del fork usan `scripts/local/latte-sync.json`, ignorado por Git:
`https://latte.aetherst.com` y la configuración pública de Cognito. Si falta ese archivo,
la compilación normal queda sin v3; un path indicado explícitamente debe existir. El archivo se incorpora
al APK; no contiene client secrets, tokens ni credenciales AWS. La app llama a la API,
no a S3 directamente.

- **app**: ejecuta la variante Android seleccionada en Rider con esa configuración.
- **Build local release**: genera los APK release con el updater, usando el mismo backend,
  y abre la carpeta de salida. La firma sigue en `scripts/local/keys/signing.properties`.

Después de cambiar la configuración de Gradle, recargar el proyecto en Rider.
Cada variante conserva su propio paquete/datos; el debug normal
usa `.dev`, preview usa `.debug` y release no tiene sufijo.

Para probar otro entorno, pasar `-PlibrarySyncV3Config=/ruta/public-v3.json`. Un valor vacío
(`-PlibrarySyncV3Config=`) desactiva v3 explícitamente. Las opciones antiguas de piloto,
fixture y loopback están retiradas; Gradle rechaza sus valores activos para evitar que
una invocación antigua seleccione accidentalmente el backend por defecto.

Registrar en Cognito el callback exacto de cada variante:
`<applicationId>.sync.v3://oauth/callback`. Los habituales son:

- `xyz.b1ack0u7.aniyomi.mi.dev.sync.v3://oauth/callback`
- `xyz.b1ack0u7.aniyomi.mi.debug.sync.v3://oauth/callback`
- `xyz.b1ack0u7.aniyomi.mi.sync.v3://oauth/callback`

Conservar la identidad y firma del fork; verificar sufijos en
[app/build.gradle.kts](../app/build.gradle.kts).

## Dónde cambiar código

| Responsabilidad | Ubicación |
| --- | --- |
| Transporte, cuenta, backup nube y WorkManager | `app/src/main/java/eu/kanade/tachiyomi/sync/v3/` |
| Coordinación local y fronteras de cuenta/privacidad | `app/src/main/java/eu/kanade/domain/sync/` |
| Motor causal y persistencia independiente anime/manga | `domain/src/main/java/aniyomi/domain/sync/`, `data/src/main/java/aniyomi/data/sync/` |
| Restauración portable y revisión | `app/src/main/java/eu/kanade/tachiyomi/data/backup/` |
| Pantallas y navegación | `app/src/main/java/eu/kanade/presentation/more/settings/screen/data/`, `app/src/main/java/eu/kanade/tachiyomi/ui/sync/` |

El motor causal vive en `aniyomi.domain.sync.causal` y `aniyomi.data.sync.causal`.
Este nombre es independiente de HTTP v3: los identificadores `aniyomi-sync/v1/...`,
los hashes y las versiones de los formatos persistidos conservan su contrato existente.

## Validación

Seguir [AGENTS.md](../AGENTS.md#pruebas-en-android), la
[matriz de pruebas de Sync](sync-test-matrix.md) y su
[guía de ejecución por rondas](sync-matrix-workflow-experiment.md). Empezar por las pruebas del módulo
afectado y verificar anime y manga por separado. Para cambios que cruzan módulos,
ejecutar `./gradlew spotlessCheck testReleaseUnitTest`.

Las pruebas JVM/SQLite de app, dominio y datos se conservan. La instrumentación Android
de Sync, el transporte causal local de debug y los scripts auxiliares de preview y
snapshots se retiraron. Su retirada no cambia la implementación de OAuth, el almacenamiento
cifrado de credenciales ni la restauración en segundo plano; elimina las comprobaciones
automatizadas Android que cubrían esas integraciones.

Validar los recorridos afectados con el APK exacto en dispositivo o emulador. Registrar
serial, modelo, versión Android/API, ABI, variante, package ID, SHA-256 del APK y las
precondiciones de cuenta y biblioteca. Exportar la evidencia necesaria y distinguir
casos aprobados, fallidos y omitidos.

Las pruebas JVM/SQLite no acreditan por sí solas OAuth con Cognito, almacenamiento
cifrado Android, ejecución de WorkManager, S3 real ni sincronización entre dispositivos.
Registrar los comandos, el binario, el entorno y los límites de cada validación;
los resultados de campañas anteriores solo acreditan los binarios y casos que probaron.

## Identidad al cambiar de fuente

El catálogo y los localizadores físicos siguen siendo responsabilidad de las
extensiones. Una migración revisada conserva las identidades anteriores y publica
sus correspondencias mediante la capacidad `migration-continuity-v2` de la API.
No transforma las operaciones históricas ni convierte una copia de progreso en un
alias irreversible. El servidor valida y comparte las correspondencias; los
clientes conservan el reductor causal y las decisiones de progreso.

El transporte guarda una publicación inmutable antes del primer HTTP. Envía páginas
acotadas y elimina el pendiente sólo tras verificar el digest del commit. Su cursor
es independiente del de eventos; aplica una migración completa y avanza ese cursor
en la misma transacción SQLite. El corte de migraciones queda limitado al anunciado
por `open`, después de recibir los eventos asociados. Las declaraciones y decisiones
locales pendientes se publican antes que las correspondencias que las referencian.

Las bases v2 usan estado causal portable, incluyendo procedencia, intención y ciclos
de reinicio, con identidades normalizadas al localizador revisado. No usan el reloj
ni IDs de SQLite. Una intención propia del destino requiere revisión y la posición
parcial sigue necesitando una decisión explícita. Los manifests locales anteriores
se conservan; si sus bases v1 no pueden convertirse con seguridad, se requiere revisión.
Las URLs equivalentes verificadas se resuelven a través de sus bindings del mismo
scope y no se infieren por nombre o número de capítulo/episodio.

La cola, los ACK y el cursor sobreviven a reinicios. Un servidor anterior que no
anuncie la capacidad conserva las migraciones pendientes localmente, sin bloquear
las operaciones ordinarias de Sync. La publicación y reconciliación se ejecutan en
el coordinador de fondo, fuera de la carga y navegación del catálogo.

Detener el seguimiento conserva el catálogo y el progreso local. Si la relación ya
estaba publicada, el cliente registra su retiro con `migrations:retire`; el servidor
añade un tombstone y conserva el commit original. Sus reintentos no reactivan la
relación. Un borrador detenido sin confirmar no se publica sólo para retirarlo.
La lectura compatible con v1 se conserva, pero compartir el retiro requiere v2.
El dominio de hashes sigue en v1 para preservar los payloads existentes.
