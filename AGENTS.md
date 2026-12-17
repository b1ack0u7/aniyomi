# AGENTS.md

Repository-wide guidance for coding agents. Use the build files and source code to verify details that may change.

## What this is

Aniyomi — an Android manga reader **and** anime player, forked from Mihon (formerly Tachiyomi). Content comes from user-installed extension APKs, not from this repo. Kotlin + Jetpack Compose, min SDK 26, compile/target SDK 36, JDK 17.

This checkout is a customized fork: `app/build.gradle.kts` uses application ID `xyz.b1ack0u7.aniyomi.mi`, `AppUpdateChecker.kt` targets `GITHUB_REPO` (`b1ack0u7/aniyomi`, or `b1ack0u7/aniyomi-preview` for preview builds), and releases use three-component semver (`major.minor.patch`) instead of upstream's four-part version. Preserve the fork's identity and behavior when adapting upstream changes.

Repository documentation under `docs/` is split by purpose: `docs/audits/` holds technical audits, `docs/todos/` holds pending plans/checklists, and `docs/sync-v3-client.md` documents the Android Latte Sync v3 client integration (with test matrices in `docs/sync-test-matrix.md` and `docs/sync-matrix-workflow-experiment.md`) — do not treat audits or todos as implemented behavior.

## Working in this repository

- Inspect `git status --short` before editing and preserve existing user changes.
- Keep changes focused on the requested behavior. Check the anime/manga counterpart and explain when only one side applies.
- Match surrounding namespaces, dependency injection, and UI patterns; avoid unrelated refactors or comment cleanup.
- Run checks appropriate to the change and report what ran, what failed, and any environment blockers. Documentation-only changes need diff and reference checks, not an Android build.
- Leave changes unstaged and uncommitted, and do not push, open/merge PRs, or tag releases unless explicitly authorized. Use `scripts/commits/commiter.py` only when commit creation is requested.

## Branches, pull requests and releases

### Task work and PRs to `dev`

- Prefer working directly on `dev` for local tasks (`git clone --branch dev git@github.com:b1ack0u7/aniyomi.git`; on an existing clone, inspect `git status --short` then `git fetch origin`, `git switch dev`, `git merge --ff-only origin/dev` when safe). Never work from `main` or target `main` for ordinary changes.
- Use a separate task branch when requested, when working in an isolated workspace, or before publishing an authorized PR (transfer local work from `dev` first). Newly created Antigravity task branches use the `agy/` prefix (`git switch -c agy/my-change`) unless another name or base is specified. Preserve all existing changes when switching or updating; never reset a shared branch to match the remote.
- Keep user-facing `CHANGELOG.md` entries under `Unreleased`. `dev` is unprotected only to permit the release maintainer's post-release fast-forward from `main`; local editing on `dev` does not authorize direct pushes — ordinary publication still goes through a PR targeting `dev` and waits for `CI / PR checks`.
- When publishing an authorized task PR, write `/tmp/pr-body.md` with the problem, behavior, anime/manga impact and validation, wait for `CI / PR checks` on the latest revision, resolve conflicts, and merge:

```sh
git push -u origin agy/my-change
gh pr create --repo b1ack0u7/aniyomi --base dev --head agy/my-change --title "fix: Describe the change" --body-file /tmp/pr-body.md
```

### Releases to `main`

- `main` is the release branch: CI accepts only PRs from this repository's `dev` branch, and its active ruleset requires an up-to-date branch, successful `PR checks`, and a merge commit (no squash/rebase, no administrator bypass, no extra approving reviewer).
- Merging work into `dev` does not authorize publishing a release. Follow [the release procedure](scripts/release/releasing.md) for version/changelog preparation, `dev` → `main` release PR, post-merge tagging (which triggers Release), and fast-forward synchronization of `main` and `dev`.
- For a release handoff, provide the task or preparation PR, current `dev` SHA, release notes, proposed version, and checks already run.

## Build and validation

Use the checked-in Gradle wrapper (currently 8.13). The daemon toolchain is pinned to Adoptium JDK 17 in `gradle/gradle-daemon-jvm.properties`. Android SDK setup belongs in the untracked `local.properties` or the local environment; SDK, build-tools, and NDK requirements are in `buildSrc/src/main/kotlin/mihon/buildlogic/AndroidConfig.kt`. Do not commit machine-specific SDK paths or signing credentials.

```sh
./gradlew :app:assembleDebug            # per-ABI + universal APKs -> app/build/outputs/apk/debug/
./gradlew :app:assembleRelease          # release APKs; R8 on by default
./gradlew spotlessCheck                 # ktlint + XML formatting; CI gate
./gradlew spotlessApply                 # autofix; review the diff for unrelated changes
./gradlew testReleaseUnitTest           # all unit tests (CI)
./gradlew :domain:testDebugUnitTest     # one module
./gradlew :domain:testDebugUnitTest --tests "tachiyomi.domain.library.model.LibraryFlagsTest"
```

Tests run on the JUnit 5 platform (`junit-jupiter` + `kotest-assertions` + `mockk`). Unit tests live in `app/src/test`, `data/src/test`, `domain/src/test`, and `core/common/src/test` (plus Python script tests in `scripts/tests/`). Start with the affected module or test class; use `spotlessCheck` and `testReleaseUnitTest` for changes that cross modules or before release validation. Reader/player behavior needs device or emulator checks when unit tests cannot cover it.

After tests or validation that compile Kotlin or invoke Gradle, clean up the build processes when the validation session ends, including after failures or cancellations. Run `./gradlew --stop` with the same Gradle user home used for the builds, then check for remaining Kotlin compiler daemons or test workers started by the session and terminate only those that are idle or orphaned. Coordinate cleanup with any other active builds sharing those daemons; do not interrupt them or use broad commands such as `pkill java`. Verify that no unused build processes from the session remain and report any cleanup that could not be completed.

- **CI & Release:** `.github/workflows/ci.yml` (`PR checks`) runs `spotlessCheck`, `testReleaseUnitTest`, and APK alignment checker regression tests on the PR merge result for every PR targeting `dev` or `main` (and manual dispatches), including documentation changes. Branch pushes do not trigger CI. `.github/workflows/release.yml` runs on `v*` tags, repeats the checks, builds `assembleRelease -Penable-updater`, and signs/publishes APKs.
- **Gradle properties:**
  - Presence flags (`=false` still counts as present — omit to disable): `-Pdisable-code-shrink` (skip R8/resource shrinking), `-Penable-updater`, `-Pinclude-dependency-info`.
  - Boolean flags (default `false`): `-PenableComposeCompilerReports=true`, `-PenableComposeCompilerMetrics=true`, `-PwarningsAsErrors=true`, `-PunsignedRelease=true` (skip `scripts/local/keys/signing.properties`).
  - Sync config: `-PlibrarySyncV3Config=<path>` (defaults to `scripts/local/latte-sync.json` when present; pass empty `-PlibrarySyncV3Config=` to disable v3 explicitly; legacy Sync flags are rejected).
- **Build types & packaging:** `debug` (`.dev`), `release`, `preview` (release + debug signing, `.debug`), and `benchmark` (profileable, non-debuggable, debug-signed, `.benchmark`, release fallbacks). There are **no product flavors**. Release signing uses `scripts/local/keys/signing.properties` when present (unless `-PunsignedRelease=true`); otherwise local release APKs are unsigned. ABI splits produce `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`, and universal APKs. `:macrobenchmark` enables only `benchmark` (see `macrobenchmark/README.md`).
- **16 KB alignment check:** `./scripts/check-16kb-alignment.sh <apk>` checks 64-bit ELF segment alignment, ZIP compression, and ZIP data offsets (requires Bash, Python 3.8+, `readelf`/`llvm-readelf`). Regression tests: `python3 -B -m unittest discover -s scripts/tests -p 'test_check_16kb_alignment.py' -v`. See `docs/audits/16kb-page-size.md` for recorded dependency blockers and recheck the actual APK after native dependency changes.

## Pruebas en Android

Este flujo se aplica a anime y manga, en dispositivo físico o emulador. No requiere un
snapshot ni un entorno con nombre específico. La integración de sync está en
[docs/sync-v3-client.md](docs/sync-v3-client.md); el comportamiento y las operaciones del
servicio se documentan en Latte-backend, enlazado desde esa guía. Los backups `.tachibk`
y los snapshots del protocolo de sync tienen sus propios contratos.
Los cambios exclusivamente documentales se verifican con diff y referencias, sin build ni sesión Android.

Usar un subagente especializado en Android cuando haga falta validar el emulador. El coordinador
centraliza Gradle para evitar builds concurrentes. Distinguir pruebas JVM/SQLite, gestos de UI,
instrumentación y comprobaciones nativas/filesystem; no transferir cobertura de un APK anterior
sin revisar los cambios afectados.

1. Comprobar los dispositivos con `adb devices -l` y elegir el serial explícitamente con
   `adb -s <serial>`. Registrar modelo, versión Android/API y ABI; verificar tamaño de página
   cuando la prueba incluya compatibilidad nativa. Si no hay dispositivo disponible, continuar
   con las comprobaciones independientes e informar qué validación Android queda pendiente.
2. Usar el APK exacto y fixtures controlados. Registrar variante, package ID, SHA-256
   (`sha256sum <apk>`) y recorridos de cada binario; comprobar el paquete instalado y las
   precondiciones de app/cuenta/biblioteca antes de ejecutar los casos.
3. Probar anime y manga por separado cuando corresponda. Para lector/reproductor cubrir
   navegación, reproducción/lectura, cambios de orientación y lifecycle afectados. La
   instrumentación o loopback no acreditan por sí solos Cognito, S3 ni sync entre dispositivos.
4. Tras reinstalar, reiniciar o reconectar el dispositivo, volver a comprobar APK y fixtures.
   Descartar PID, handles de depuración y estado RAM anteriores. Distinguir un crash de app
   de una caída del emulador; no atribuir cobertura a casos interrumpidos. Detener o recrear
   la app está permitido para pruebas de lifecycle.
5. Exportar al host logs, capturas, resultados SQL/nativos y hashes necesarios. Informar los
   casos aprobados, fallidos u omitidos y sus límites. Los inventarios y exportaciones de
   evidencia no son un procedimiento de recuperación del dispositivo.

## Parallel anime and manga stacks

This is the defining fact of the codebase. Aniyomi carries Mihon's entire manga stack *and* a parallel anime stack. They are separate types, separate tables, separate databases — not a shared generic abstraction:

| Manga side | Anime side |
| --- | --- |
| `Manga` / `Chapter` | `Anime` / `Episode` |
| `MangaSource`, `CatalogueSource`, `HttpSource` | `AnimeSource`, `AnimeCatalogueSource`, `AnimeHttpSource` |
| `SManga`, `SChapter`, `Page` | `SAnime`, `SEpisode`, `Video`, `Hoster` |
| `Database` (`data/src/main/sqldelight`, pkg `tachiyomi.data`) | `AnimeDatabase` (`data/src/main/sqldelightanime`, pkg `tachiyomi.mi.data`) |
| `MangaDatabaseHandler` | `AnimeDatabaseHandler` |
| `ReaderActivity` / `ReaderViewModel` | `PlayerActivity` / `PlayerViewModel` (mpv-android) |
| `MangaExtensionManager` | `AnimeExtensionManager` |

Packages mirror this with `.../manga/` and `.../anime/` subpackages throughout `domain`, `data`, and `app/ui`. When touching either side, look for its counterpart and assess whether the same defect or behavior applies. Reader, player, and media-specific logic can intentionally differ; do not force symmetry where it does not fit.

Genuinely shared domain logic lives in shared packages such as `tachiyomi.domain.category.model`, `tachiyomi.domain.library.{model,service}`, `tachiyomi.domain.download.service`, `tachiyomi.domain.storage`, `tachiyomi.domain.release`, `mihon.domain.extensionstore.{model,service}`, and `aniyomi.domain.sync.*`.

## Module layout

- `:app` — Compose UI, activities, extension loading/installing, downloads, backup, trackers, reader, player, DI wiring.
- `:domain` — models, repository *interfaces*, and interactors (use cases). Built as an Android library, with Android/AndroidX dependencies; keep UI rendering in the presentation/app modules.
- `:data` — SQLDelight schemas + repository implementations. Two databases (see table above).
- `:source-api` — the API extension APKs compile against (`SManga`/`SAnime`, filters, `HttpSource`). Treat it as public API: preserve binary compatibility, method signatures, and serialized contracts used by existing extensions. Assess compatibility explicitly when changing it.
- `:source-local` — the built-in "Local" source that reads from device storage.
- `:core:common` — networking (`NetworkHelper`, OkHttp interceptors), preferences (`PreferenceStore`), storage, coroutine/lang utils, torrent (bencode) support.
- `:core:archive` — libarchive wrapper (CBZ/ZIP/EPUB).
- `:core-metadata` — ComicInfo and similar metadata formats.
- `:presentation-core` — shared Compose components/theme; `:presentation-widget` — homescreen widgets (Glance).
- `:i18n` (`MR`) / `:i18n-aniyomi` (`AYMR`) — moko-resources string modules.
- `:macrobenchmark` — baseline profile generation using the `benchmark` build type.

Version catalogs live under `gradle/`: `libs.versions.toml`, `androidx.versions.toml`, `compose.versions.toml`, `kotlinx.versions.toml`, `aniyomi.versions.toml` (accessors: `libs`, `androidx`, `compose`, `kotlinx`, `aniyomilibs`). Shared build logic lives in `buildSrc` as `mihon.*` convention plugins.

## Package-name convention (four coexisting namespaces)

- `eu.kanade.tachiyomi.*` — legacy Tachiyomi code (UI, data services, extensions).
- `tachiyomi.*` — the clean domain/data/core layers.
- `mihon.*` — newer upstream Mihon code (migrations, archive, upcoming feature).
- `aniyomi.*` — Aniyomi-specific additions (torrent, anime domain extras).

They are not layered by prefix — pick the namespace that matches the surrounding code of the file you're editing.

## Architecture patterns

**DI is Injekt, wired manually.** Modules are imported in `App.onCreate`: `PreferenceModule`, `AppModule` (`app/src/main/java/eu/kanade/tachiyomi/di/`), `DomainModule`, `SYDomainModule` (`app/src/main/java/eu/kanade/domain/`). Register new interactors/repositories in the appropriate existing module with `addFactory { … }` / `addSingletonFactory<Iface> { Impl(get()) }`. Consumers use `Injekt.get()` / `injectLazy()`, often as constructor defaults so dependencies can be supplied in tests.

**UI is Voyager + Compose.** `MainActivity` → `HomeScreen` → top-level `Tab`s (`AnimeLibraryTab`, `MangaLibraryTab`, `UpdatesTab`, `HistoriesTab`, `BrowseTab`, `MoreTab`, with one configurable tab moved into More per `NavStyle`); only Library has separate top-level tabs, while Updates, History, and Browse host anime/manga sub-tabs inside `TabbedScreen`. Per-screen state lives in a `StateScreenModel<State>` (`*ScreenModel.kt`) that exposes an `@Immutable` state class; the pure Compose rendering lives under `eu/kanade/presentation/`. `eu/kanade/tachiyomi/ui/` holds the screens/screen models, `eu/kanade/presentation/` holds the composables they render. Reader and player are separate Activities, not Voyager screens.

**Data flow:** SQLDelight `.sq` query → `*DatabaseHandler` (`subscribeToList`/`awaitOne`, dispatching to IO) → `*RepositoryImpl` in `:data` → repository interface in `:domain` → interactor in `:domain` (or `app/.../eu/kanade/domain/`) → screen model. Interactors are named as verbs (`GetAnimeCategories`, `SetSeenStatus`, `UpdateChapter`).

**Database startup gating:** `App.onCreate` opens `tachiyomi.db` and `tachiyomi.animedb` sequentially on IO via `DatabaseInitializer` (`mihon/core/database/`) using `DatabaseMigrationCallback` (which tracks `Migrating`/`Failed` state, runs `PRAGMA foreign_key_check` after upgrades, and enables FK + WAL on open; `MangaLibraryMigration.mergeMemos` is manga-only). Both `*DatabaseHandler`s, `App` widget init/`Migrator`, `AppModule` pre-warming, and `MainActivity` (`DatabaseInitializationScreen` + `ExternalPlayerResultViewModel`) suspend on `awaitReady()`. The four library/metadata WorkManager jobs (`{Anime,Manga}{Library,Metadata}UpdateJob`) check `awaitReadyOrFailure()` and return `Result.retry()` on startup failure; other workers rely on handler suspension unless updated similarly.

**Source request coordination:** `SourceRequestCoordinator` (`eu.kanade.tachiyomi.network`) persists per-source cooldowns/challenge pauses separately for manga and anime and gates library updates, suggestion fallback searches, `MangaDownloader`, and `AnimeDownloader` source discovery (not media transfer). HTTP 403 `forbidden` pauses, `SourceAccessRestriction` warnings/recovery UI (`MangaScreenModel`, `ReaderActivity`/`ReaderViewModel`), `withReaderRequest` (`HttpPageLoader`), and smart download pacing (`MangaDownloadLimiter`) are **manga-only**; the anime player only uses `SourceRequestCoordinator.isRetryable` (for downloader error propagation), and global search uses a separate `SearchRequestCoordinator`. Per-host Cloudflare WebView solves are coalesced in `:core:common` by `CloudflareChallengeCoordinator` inside `CloudflareInterceptor`. See `docs/audits/smart-manga-downloads.md`.

**Preferences** are `PreferenceStore`-backed objects grouped by concern (`BasePreferences`, `UiPreferences`, `PlayerPreferences`, …). Each `Preference<T>` exposes `.get()`, `.set()`, `.changes()`, plus an `asState(scope)` extension (`eu.kanade.core.preference`) for Compose.

**App-version migrations** (not DB migrations) live in `app/src/main/java/mihon/core/migration/migrations/`. Add a `Migration` with the appropriate version float to that package's `Migrations.kt` list when a release needs to rewrite preferences or data. `Migrator` runs them on startup after `DatabaseInitializer.awaitReady()`; follow existing ordering and version conventions.

## Making common changes

**Database column/table:** add a numbered `.sqm` in `data/src/main/sqldelight/migrations/` (manga) or `data/src/main/sqldelightanime/migrations/` (anime — note the separate, higher version sequence), update the matching `.sq` file, then thread the field through the mapper in `:data`, the model in `:domain`, and backup serialization if it should survive a backup/restore.

**Strings:** edit English base resources under `i18n/src/commonMain/moko-resources/base/` (`MR`) or `i18n-aniyomi/src/commonMain/moko-resources/base/` (`AYMR`, Aniyomi additions). Reuse existing keys when appropriate. Translations are maintained through Weblate; avoid bulk edits to translated or generated resources.

**New preference:** app settings are included automatically when app-settings backup is selected: `PreferenceBackupCreator.createApp(includePrivatePreferences)` reads `preferenceStore.getAll()`. Opt out through `Preference.appStateKey(...)` (internal state; never backed up) or restrict secrets with `Preference.privateKey(...)` (included only with `BackupOptions.privateSettings`). Only `Int`/`Long`/`Float`/`String`/`Boolean`/`Set<String>` are supported; other values are dropped by `toBackupPreferences()`. `getEnum` stores the constant name and falls back to the default on an unknown one.

### Backup compatibility rules

Restore has to tolerate backups written by a *newer* app (downgrade). `PreferenceRestorer` merges rather than replaces, dispatches on the `PreferenceValue` subclass, and guards each write with a nullable type check (`prefs[key] is Int?`) — so an unknown key is written blindly and a key whose type changed is still skipped silently. Thrown restore or scheduling exceptions are logged to logcat and returned as sanitized `List<String>` entries (without preference keys or values) that `BackupRestorer` appends to `aniyomi_restore_error.txt`. Three things break downgrade tolerance:

- **Preserve the six `PreferenceValue` subclasses and their serialized names.** The sealed hierarchy uses fully-qualified class names as polymorphic discriminators. An older decoder cannot read a backup containing an unknown subclass; `BackupReader.decode` (`BackupStream.kt`) turns the `SerializationException` into an `IOException` for the whole file. Encode new settings using the existing supported types.
- **Never reuse a preference key with a different type.** On a downgrade the value gets written with the new type, and the older app later blows up with `ClassCastException` inside `SharedPreferences.getX` — outside the restorer's `try/catch`. Use a new key and migrate in `mihon/core/migration/migrations/`.
- **Custom `getObject` serializers must tolerate garbage** and fall back to the default, the way `getEnum` does.

Active backup models live in `app/src/main/java/eu/kanade/tachiyomi/data/backup/models/`; `backup/full/models/` is unused legacy code (follow `BackupStream.kt` and `BackupRestorer.kt` imports). Add fields with defaults and unique `@ProtoNumber`s; use the 500+ range for Aniyomi-only fields on the top-level `Backup`, and register any new top-level `@ProtoNumber` in `METADATA_FIELDS` and `BackupWriter.writeMetadata` in `BackupStream.kt` or `BackupReader` will skip it silently on restore. Preserve existing numbers and legacy decoding, including retired numbers (100, 102). Unknown fields can be skipped, but changing an existing field's type or nested serialization can still break compatibility. Existing backup tests live under `app/src/test/java/eu/kanade/tachiyomi/data/backup/`; add targeted compatibility coverage there when changing this format.

## Using Mihon as a reference

For manga bugs with an upstream counterpart, check Mihon's implementation/history before writing a fix when available. Adapt the underlying fix to this fork's names, resource split, databases, and anime counterpart; a clean cherry-pick does not establish correctness.

Inspect remotes before fetching (`git remote -v`) to verify whether a `mihon` remote is configured and check its actual default branch rather than assuming the branch name. For a checkout using `mihon/main`:

```sh
git remote -v
git fetch mihon
git log -1 -i --grep="Merge from Mihon" --format="%h %ad %s" --date=short   # last sync point
git log mihon/main --oneline -- <path/to/counterpart/file>                  # file history
git show mihon/main:<path/to/counterpart/file>                              # read upstream's version
```

Upstream paths often omit our `Manga` class prefix and `/manga/` package segment. Locate the actual counterpart before comparing. If a fix is derived from upstream, record the commit reference in the change summary and, when requested, the commit body.

Fix directly here when the code is Aniyomi-specific, upstream lacks a suitable fix, or upstream is unavailable. Report any lookup limitation and continue with local evidence. Always assess the anime counterpart independently; Mihon cannot validate it.

## Style and commits

Spotless/ktlint (`intellij_idea` style) with 120-char lines, 4-space Kotlin indent, trailing commas allowed, and star imports disabled entirely. Composable function naming is exempt from ktlint's function-naming rule.

When commits are requested, use Conventional-Commits-style messages with **no scope** and a capitalized subject: `feat: Add torrent streaming support`. Allowed types: `build`, `chore`, `ci`, `docs`, `feat`, `fix`, `perf`, `refactor`, `style`, `test`. `scripts/commits/commiter.py` can create local commits from an explicitly supplied JSON plan; `scripts/local/` is ignored. It never pushes.

## Code comments — keep them scarce

- Prefer clear names, types, and small functions. Add comments only for a non-obvious constraint or reason.
- Keep comments to 1–2 lines, or three for a subtle constraint. State decisions at their source; mirrored stacks may each need a short note.
- Avoid narrating the code, describing the diff, explaining language basics, or adding banner dividers. Use descriptive test names instead of explanatory test comments.
- Preserve useful public API KDoc in `:source-api`; extension developers depend on it.
- Update or remove misleading comments in code you actually change. Keep unrelated cleanup out of the diff.
