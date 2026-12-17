# Changelog

All notable changes to this project will be documented in this file.

The format is a modified version of [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
- `Added` - for new features.
- `Changed ` - for changes in existing functionality.
- `Improved` - for enhancement or optimization in existing functionality.
- `Removed` - for now removed features.
- `Fixed` - for any bug fixes.
- `Other` - for technical stuff.

## Unreleased

### Added

- Share trusted anime and manga extension APKs through Sync and install or update them from Browse without creating a cloud backup.
- Reorganize Backup and Sync with reusable navigation, per-library summary/review/progress tabs, reviewed account actions and separate local/cloud backup flows.
- Show anime and manga Latte Sync upload and download percentages from committed changes, with separate backup preparation and verification phases.
- Add an opt-in production Latte Sync v3 transport for anime and manga, with resumable cloud backups and explicit retained-library review after server recovery.
- Show separate Anime and Manga sync phases, verified transfer progress, saved publication counts and recent activity.
- Review portable backup contents and components before importing, without requiring a sync account, and reopen local import progress and results from Backups.
- Negotiate large-library sync and recover signed compressed checkpoints for manga and anime, with resumable publication between bounded passes.
- Restore and sync from one screen in the opt-in Sync app. Empty libraries can recover directly from the account, and devices with local data keep the incorporation review.
- Restore reviewed manga and anime backups in the background with progress notifications, preserving settings changed while restoration is running, including changes back to the original value.
- Process imported categories and history through title-scoped Sync batches, reuse validated events, and acknowledge committed delivery echoes without replaying the library.
- Add an isolated debug build for measuring the original on-device file restore for manga and anime.
- Add opt-in timing for reviewed file restore, including local SQLite writes, Sync replay and background publication.
- Finish reviewed manga and anime restores on the device while Sync and authorized cloud backup updates continue in the background.
- Sign in with Cognito in the isolated Sync test app and manage up to four active devices for anime and manga. Reconnecting a device preserves its pending changes and sync progress.
- Sync public app settings, saved filters, and anime and manga extension repositories automatically in the opt-in fixture, with review for conflicting changes.
- In the opt-in Sync test app, create and review cloud backup copies for anime and manga, and download eligible copies as portable `.tachibk` files.
- Review required extensions after incorporating an anime or manga library, and open extension actions from titles with missing sources.
- Add opt-in Sync integration for the normal manga and anime libraries in a dedicated debug test app, with separate progress and an incorporation review before publication
- Save anime season presentation defaults and review which favorites receive those display settings, with incognito and stale-selection protection
- Add reviewed manga and anime migration with explicit chapter/episode correspondences, guarded local tracker-association transfer, and recoverable per-database confirmation
- Review incoming tracker progress for supported account contexts, with stale-account and identity checks and no tracker echo or reading activity; keep association/import from MyAnimeList, AniList, Kitsu, Shikimori, Bangumi and Simkl gated until their account context is complete
- Add guarded favorite and category choices from manga and anime source results, with temporary incognito changes and protection against replaced results and stale dialogs
- Bind manga and anime update-notification read/seen, download and opening actions to their original public selection, with single-use buttons, guarded effects and explicit expiration after process loss; new public notification downloads retain their identity across queue restoration, and synchronization remains disabled by default
- Add guarded favorite and category choices from manga and anime history, with temporary incognito changes, observed identity checks and cover caching based on public state; synchronization remains disabled by default
- Keep manual library and update-list changes temporary in global or source incognito for manga and anime, with RAM-only detail/reader/player continuity, stale-selection protection and explicit file-action gates
- Add controlled per-library sync snapshot preparation, review and local recovery, preserving pending changes and history deletion barriers; synchronization remains disabled by default
- Add manga and anime local category settings review and deletion/association previews, with pending-review notices after incorporation, import and restore; manual category updates verify the observed category and expire after process or context changes, while synchronization remains disabled by default
- Add guarded manga and anime history deletion with causal privacy barriers, offline pending operations and recoverable independent local deletion across both libraries; synchronization remains disabled by default
- Add controlled current and legacy backup import previews for manga and anime, with resumable per-library decisions and explicit recovery of original history dates; synchronization remains disabled by default
- Add existing-library previews and resumable local incorporation for controlled manga and anime synchronization, preserving discrepancies and entries without extensions; synchronization remains disabled by default
- Add explicit conflict decisions, category association previews, public and temporary private progress cycles, and explicit separation of cyclic anime season links; controlled synchronization remains disabled by default
- Add explicit anime season organization with parent, descriptive number and manual order decisions
- Protect shared category dialogs and title category choices from stale bindings and incomplete organization contexts
- Keep category organization and season presentation changes temporary in incognito, and connect category dialogs to controlled collection contexts without enabling synchronization

### Changed

- Separate backup restore sources from Sync recovery and remove the duplicate cloud restore entry.
- Add manual local and cloud backups to automatic backup settings, restarting only the matching interval after successful creation.
- Offer separate local backup import and Sync recovery paths during onboarding, keeping setup open until recovery succeeds or is explicitly skipped.
- Remove the legacy Sync pilot and HTTP v1/v2 debug flows, and use reviewed restore for local backups.
- Configure normal app and local release builds to use the Latte backend at latte.aetherst.com.
- Separate dated cloud backups from the current synchronized library and keep Sync recovery in the restore source chooser.
- Add a device-specific cloud backup interval, retain cloud backup lists while refreshing, and remove the duplicate schedule link from cloud restore.
- Default backup import to include sensitive settings and extensions, with entries outside the library excluded.
- Separate synchronization, library summaries, decisions, settings and backups, with compact title reviews and technical details on demand.
- Clarify browser sign-in, device linking and sync activation, and show linked devices and expiring sessions in the Sync account screen.
- Manage anime, manga, and synced settings from one Sync screen. Review pending libraries together and apply settings conflict choices in a batch.
- Find anime and manga backups, restore, and advanced recovery under Settings → Data and storage → Backup and sync. Review additions and differences before restoring a backup file.

### Improved

- Upload cloud backup blocks and publish components in bounded batches, persist incremental checkpoints and resume uncertain commits without overwriting conflicts.
- Reduce cloud backup database round trips and skip serialization of unselected content while preserving existing backup formats.
- Share reviewed source migrations between devices with durable confirmations and preserve pending offline progress across source changes.
- Keep manga and anime catalogues local and synchronize personal state on demand, preserving explicit unread and reset decisions.
- Preserve progress for retired catalogue items and reviewed source migrations, with local conflict and position review.
- Keep reading and playback usable offline with Sync enabled, and preserve absent catalogue state in backups.
- Show local manga, anime and category data before preparing Sync observations, and back off transient Sync failures.
- Open manga and anime details with batched Sync reads and shared observations, avoiding repeated library replay.
- Complete missing Spanish translations across the app and select all backup import sections by default, while excluding entries outside the library.
- Separate backup content selection from review, group manga and anime differences before additions, and clarify import decisions and season dependencies. Keep review guidance in a help tooltip.
- Reduce repeated preparation and publication work for manga and anime Sync while preserving reviewed decisions and durable confirmations.
- Apply imported manga and anime continuation progress through the guarded title projection path during Sync.
- Reuse incorporation plans and update job progress without rewriting unchanged plans during Sync preparation.
- Recover content sessions and check command retries with scoped queries, and avoid a duplicate local Sync reduction.
- Reuse incorporation preview state and batch title eligibility checks for manga and anime Sync.
- Keep sparse Sync projection indexes limited to rows with identities, leaving more SQLite space available for reuse.
- Confirm synchronized manga and anime changes with bounded metadata queries and reuse decoded wire operations.
- Prepare manga and anime library identities in batches and reuse them when badges or downloads change.
- Check updated libraries without empty Sync deliveries when the Latte server supports delivery status.
- Allow signing in again directly from the Sync account screen and manually retrying saved connections after temporary failures.
- Open synchronized manga and anime libraries using persisted title projections instead of replaying the full Sync history.
- Apply ordinary cloud library changes by affected title instead of replaying the full catalog for every page, for both manga and anime.
- Align cloud backup loading indicators with the available width and settings margins, including automatic backups and creation/review flows; restore control insets, label alignment, wrapping and scrolling across Sync, backup import/review, creation and recovery.
- Keep reader and player preferences local to each device while retaining them in manual backups.
- Reconnect saved Sync accounts automatically after temporary connection failures and preserve credentials on permission errors.
- Match Backup and Sync navigation, account, devices, preferences and backup options to standard settings lists; reserve cards for anime/manga status, operations, issues and pending reviews, with one shared connection notice.
- Upload pending anime and manga changes before receiving their confirmations, count uploaded titles, and keep sync progress stable between batches.
- Receive manga and anime Sync event pages and fresh imported history in batches, while keeping privacy controls ordered.
- Recover large manga and anime libraries without rebuilding the full catalog after each chapter or episode binding.
- Reduce Sync replay during reviewed manga and anime backup restores by writing compatible changes in one batch.
- Choose whether to restore titles outside the library, and jump back to the start of any expanded backup review section.
- Restore reviewed anime and manga backups with fewer Sync rebuilds by grouping changes for each title.
- Restore the anime and manga libraries in parallel, show their progress independently, and apply settings after both libraries finish.
- Group anime and manga backup reviews into collapsible sections, jump to the next unresolved decision, and show restore progress and results separately from cloud publication.
- Clarify sync confirmations and separate instructions, affected data, and actions for history deletion, progress cycles, season organization, backup import, migration, and incoming tracking
- Improve spacing and controls in sync category and anime season dialogs, and add the missing Spanish sync translations
- Reduce repeated identity hashing, event decoding and wire validation allocations during controlled local library incorporation and backup import, preserving existing previews, privacy barriers and resumable decisions

### Fixed

- Keep the video player responsive when returning from the background before its video surface is ready.
- Preserve public Sync progress-review selections across rotation while recapturing current decision authority.
- Resume the observed Sync continuation from anime and manga details, including saved positions on completed chapters and episodes.
- Preserve anime and manga timestamps when Sync reapplies unchanged favorites, progress and bookmarks.
- Sequence continuation resets within chapter and episode selections without covering unseen remote progress.
- Keep sparse synchronized progress in backup review revalidation so unchanged entries can restore their catalogue.
- Persist initialized metadata for newly restored anime and manga to avoid unnecessary source refreshes.
- Keep automatic local backup schedules per device when sharing settings through Sync.
- Refresh anime and manga category actions when Sync finishes preparing their observation.
- Keep selected chapter and episode actions available across their own local catalogue refresh.
- Keep large-library privacy replays indexed after activity redaction while preserving erased-session checks.
- Publish pending history-clear barriers before retrying their dependent anime and manga redaction controls.
- Allow progress decisions after title preparation while expiring captured decisions that lose their context.
- Keep Sync network state current across startup and default-network changes, and distinguish connection waits.
- Materialize newly received anime and manga after an empty library was approved without republishing local data.
- Keep independent settings syncing when category references are ambiguous, preserving those references for review.
- Read large anime and manga backup import plans in bounded chunks so pending work can reopen and resume on Android.
- Install the exact shared anime or manga extension APK when its repository offers the same version with different bytes.
- Distinguish installed extensions, pending trust and installer outcomes when restoring backups, and finish onboarding after the library is restored despite extension issues.
- Revalidate synchronized settings independently of unrelated library changes and retain pending reviews during concurrent updates.
- Match conflict choices to the app dialog layout with accessible touch targets and scrolling for long values.
- Bind manga and anime detail actions to the displayed causal observation so received bookmarks and completion can be reversed without absorbing unseen changes.
- Keep biometric lock, lock timeout, screen protection and notification privacy local during automatic Sync.
- Require the app lock when opening the Sync account screen and preserve its screenshot protection.
- Retry manga and anime library loads when catalog rows disappear during preparation, preserving selection and incognito checks.
- Renew authorized activation permits while committing large manga and anime checkpoints, preserving session and privacy checks.
- Resume automatic recovery of empty manga and anime libraries after a session refresh, preserving completed steps and history deletion barriers.
- Resume large manga and anime library incorporations from the saved step when the job plan exceeds Android's cursor window.
- Keep unknown chapter and episode numbers distinct from number zero in cloud restore, and preserve manga and anime category assignments when categories share a sort position.
- Allow valid Sync publication responses longer than the default network read timeout.
- Preserve hidden local manga history and reading durations when restoring a backup with Sync active.
- Save library incorporation progress after each step and avoid redundant database work during manga and anime Sync.
- Keep internal device timestamps out of automatic shared settings to avoid unnecessary conflicts between devices.
- Use the latest seek target in Player and save progress only after playback reports its position.
- Keep the app responsive when Player closes while media I/O is stalled.
- Avoid publishing duplicate category presence and order decisions when incorporating categories already projected by Sync in manga and anime.
- Let a new manga or anime Sync writer check whether the server committed a previous writer's pending changes before allowing publication.
- Keep sync migration actions visible, distinguish backup import from library incorporation, and expose checkbox state to accessibility services.
- Prevent delayed manga and anime updates from writing to replaced entries or arming actions for them. Confirm new automatic downloads against the original entries and current eligibility before saving the queue.
- Preserve incorporated chapter and episode history during catalog refreshes when the sync provider is unavailable
- Retain anime video loads that finish resolving during HOME so playback can start when returning to the Player
- Apply the private native playback profile to global and per-source incognito before loading media, and reject stale playback initialization without changing public source configuration
- Preserve manga and anime local category references after deletion until explicit review, keeping unrelated categories and the other library intact
- Use current bookmark state when applying configured download removal after manual read or seen actions
- Queue the correct episode for configured download removal after saving progress returned by an external player
- Preserve personal marks and reading or playback position when source metadata refreshes complete concurrently
- Protect manga and anime list actions and secondary menus during private browsing; require reopening stale views and keep pending sync/import actions behind an explicit gate
- Keep reader/player session progress and connected title-detail content actions temporary in incognito mode, including configured trackers and external-player returns

## [v0.24.0] - 2026-12-16
### Added

- Support tracker `id:` searches for AniList, Bangumi, Kitsu and Shikimori in manga and anime, and decimal/base36 IDs for MangaUpdates in manga; adapted from Mihon snapshot [d001e6f21](https://github.com/mihonapp/mihon/commit/d001e6f21)
- Add tracker profile refresh with loading and error feedback, separate display names, and cancellation when leaving settings or changing accounts; adapted from Mihon [01e3f8c60](https://github.com/mihonapp/mihon/commit/01e3f8c60)
- Follow the Kitsu account's simple, regular or advanced rating system in manga and anime while preserving existing scores and backup compatibility; adapted from Mihon [a82baac3e](https://github.com/mihonapp/mihon/commit/a82baac3e) and [ec614bb4c](https://github.com/mihonapp/mihon/commit/ec614bb4c)
- Support library search expressions with fields, comparisons, parentheses, negation and `&&`/`||` in manga and anime, including seen/unseen and episode-count aliases; adapted from Mihon [e7ec672c8](https://github.com/mihonapp/mihon/commit/e7ec672c8)
- Add a Wi-Fi preference for full manga reader preloading, with bounded parallel page requests shared by source and cancellation when moving through a chapter; adapted from Mihon [3e5d593e2](https://github.com/mihonapp/mihon/commit/3e5d593e2)

### Improved

- Rebuild manga and anime databases with unique identities, safe duplicate merging and faster library queries without multiplying entries by category; adapted from Mihon PRs [#3805](https://github.com/mihonapp/mihon/pull/3805) and [#4022](https://github.com/mihonapp/mihon/pull/4022), preserving fork-specific backup and season data
- Show database migration progress and copyable errors with retry during startup, preserving the previous database when incompatible anime season relationships prevent migration (exporting a `.tachibk` backup before updating is recommended)
- Stream manga and anime backup creation, validation and restoration, with batched queries and compatibility with existing backup formats; adapted from Mihon [771ba33a3](https://github.com/mihonapp/mihon/commit/771ba33a3)
- Initialize anime and manga extensions in the background, wait for their sources before using them, show copyable load errors and reload when trust or adult-content settings change; adapted from Mihon PRs [#3788](https://github.com/mihonapp/mihon/pull/3788), [#3841](https://github.com/mihonapp/mihon/pull/3841), [#3953](https://github.com/mihonapp/mihon/pull/3953) and [#3954](https://github.com/mihonapp/mihon/pull/3954)
- Select extension updates from repositories with matching signing keys and verify the downloaded APK signature, package and offered version before installation in both stacks; adapted from Mihon [093841105](https://github.com/mihonapp/mihon/commit/093841105)
- Subscribe to manga and anime library tracks only while tracker filters or score sorting need them, and reuse source lookups per library update; adapted from Mihon [940272f75](https://github.com/mihonapp/mihon/commit/940272f75) and [f027de8c2](https://github.com/mihonapp/mihon/commit/f027de8c2)
- Read queued and downloaded chapter/episode states in batches when opening title details, and snapshot queued downloads for update lists; adapted from Mihon [fb8e640d6](https://github.com/mihonapp/mihon/commit/fb8e640d6)
- Add an optional playback buffer target and coordinate progressive filling, seeks and manual pauses with the player watchdog
- Bound automatic server alternatives with a configurable per-episode budget shared by resolution, opening, EOF and stall failures, while keeping manual selection available
- Remember Pinned/All and Has results when reopening anime or manga search; opening a link limited to one extension preserves the saved source selection
- Retry empty anime and manga searches once with normalized punctuation and spacing, preserving other sources' results and using the successful query for source navigation and pagination
- Explain empty global searches, missing enabled or pinned sources, and errors hidden by the results filter, with recovery actions for anime and manga
- Release search request resources and observers from previous queries, and bound simultaneous global source requests on both sides; adapted from Mihon [a4780e4ed](https://github.com/mihonapp/mihon/commit/a4780e4ed) and [2d1d2e4ca](https://github.com/mihonapp/mihon/commit/2d1d2e4cabc404461b3346b31b71c16cbca3be7b)
- Add missing Spanish text for reader preloading, extension load errors and WebView renderer exits

### Fixed

- Recover manga and anime history without backing up reading or playback progress, keep historical titles outside the library in subsequent backups, and report older history entries that cannot be matched safely
- Preserve hidden manga and anime categories in backups, retaining local visibility when older backups omit it
- Allow backups containing only extension APKs and reject exports with no selected content available
- Include app and source preference failures in the restore error report without exposing preference values
- Prevent concurrent manga and anime progress notifications from interrupting partially completed restores
- Restore manga and anime category preferences using their respective backup categories
- Combine categories of repeated titles within older backups without mixing categories from different restores
- Preserve progress, marks and history when restoring older manga and anime backups with duplicate chapters or episodes; adapted from Mihon [6ee529c5a](https://github.com/mihonapp/mihon/commit/6ee529c5a) and [306befb21](https://github.com/mihonapp/mihon/commit/306befb21)
- Preserve pending manga and anime downloads when database migration merges duplicate titles or items, and keep each download queue separate
- Merge manga memo keys and recover non-empty metadata from duplicate records during database migration
- Preserve categories of titles outside the library during database migration; adapted from Mihon [93cc07511](https://github.com/mihonapp/mihon/commit/93cc07511)
- Keep pending manga and anime workers from opening databases before startup migration succeeds, and retry pending updates after a migration failure
- Keep external player results pending through database initialization failures and activity recreation while allowing startup recovery
- Isolate pending manga and anime tracker updates, bind them to their original links and recorded logins, and preserve ambiguous legacy entries
- Retry failed anime tracker updates, including returns from external players
- Preserve tracker start-date timestamps across time zones for anime and manga; adapted from Mihon [ee5939454](https://github.com/mihonapp/mihon/commit/ee5939454)
- Preserve the range selection anchor when deselecting titles, selecting all or inverting selection in manga and anime libraries
- Pause manga source requests after HTTP 403 until manually resumed (including from the reader with an empty download queue), stop image retries and queued chapters even without smart pacing, share reader/download HTTP 429 cooldowns without slowing normal reads, and show live countdown warnings with explicit retry in manga details and the reader even when page lists are cached
- Bound manga reader preloading, preserve active transfers across page changes, require explicit retries for failed pages, and prevent canceled preload plans or evicted cache entries from bypassing transfer admission
- Coordinate manga and anime source suggestion searches and stop remaining queries after access denial or rate limiting
- Keep library filters and other adaptive dialogs fully visible around system bars and display cutouts in anime and manga
- Draw static webtoon pages in bounded immutable strips, release large pages offscreen and reload safely without replacing the existing reader or its SSIV fallback; adapted from Mihon [b5856135c](https://github.com/mihonapp/mihon/commit/b5856135c)
- Wire the paged reader split and invert controls to their own preferences, keep the same page when adjacent chapters load, and separate preprocessed split pages by chapter; adapted from Mihon [51b61a36e](https://github.com/mihonapp/mihon/commit/51b61a36e) and [3156b4a1c](https://github.com/mihonapp/mihon/commit/3156b4a1c)
- Coordinate concurrent Cloudflare challenges by host, cancel waiting requests cleanly, and solve non-GET challenges from the site root while retrying the original request; adapted from Mihon [5a5ff22c3](https://github.com/mihonapp/mihon/commit/5a5ff22c3) and [7ae858e60](https://github.com/mihonapp/mihon/commit/7ae858e60)
- Filter unsafe WebView headers including Origin, restrict source headers to their host in anime and manga, and recover from renderer exits in visible and Cloudflare WebViews; adapted from Mihon [5f63c983d](https://github.com/mihonapp/mihon/commit/5f63c983d), [a01867dc3](https://github.com/mihonapp/mihon/commit/a01867dc3) and [649fc83ff](https://github.com/mihonapp/mihon/commit/649fc83ff)
- Tolerate invalid extension filters, cancel only the requested extension installation, and fail safely when system installation confirmation is unavailable in anime and manga; adapted from Mihon [c9e1b6e96](https://github.com/mihonapp/mihon/commit/c9e1b6e96), [ae749bb4f](https://github.com/mihonapp/mihon/commit/ae749bb4f), [07b9fb695](https://github.com/mihonapp/mihon/commit/07b9fb695) and [2df48e19a](https://github.com/mihonapp/mihon/commit/2df48e19a)
- Prevent a crash when Android saves the player settings screen after the app goes into the background
- Keep player buffering and recovery sliders compact by separating their descriptions from the value badge
- Respect disabled slider preferences in player and manga reader settings
- Resume fallback playback after a stream ends without meaningful progress, preserving explicit pauses instead of inheriting mpv’s automatic EOF pause
- Synchronize anime player MediaSession state, position, speed and duration with mpv, including pause, buffering, seeks and episode changes; stop playback when the system requests Stop
- Wait for an attached player surface before loading videos, preserving pending load options and rejecting stale episode or server results
- Keep reverse landscape playback horizontal, restore saved video aspect on load and resize, and calculate Stretch from the player surface
- Respect the disabled PiP preference for automatic entry, refresh PiP video dimensions safely, and honor the video cutout preference while keeping controls clear of cutouts
- Keep CPU debanding and software YUV conversion in one player filter chain, preserve the hardware YUV guard, and tolerate unknown decoder values
- Close mpv script, script-option, shader and font streams after copying; apply player cutout attributes and read the status-bar preference when showing controls
- Preserve episode progress when an external player returns no usable playback times, and accept integer or long result extras
- Pause after a played episode ends with autoplay disabled, preserving failed-stream recovery, and avoid saving unchanged player aspect preferences
- Prevent old global searches and source retries from replacing newer results, preserve simultaneous source responses, and isolate incompatible extension errors on both sides; concurrent result handling adapted from Mihon [4c88f0264](https://github.com/mihonapp/mihon/commit/4c88f0264)
- Keep unapplied filter edits separate from active search pages and handle source sort filters without an initial selection for anime and manga
- Preserve source suggestion pagination when reopening cached results and allow retrying failed searches without caching network failures as empty results

### Other

- Update Okio, Jsoup, Conscrypt and compatible AndroidX libraries, plus MockK and Spotless
- Resolve FlexibleAdapter 5.1.0 from Maven Central instead of the unavailable JitPack snapshot; adapted from Mihon [737fdbfbf](https://github.com/mihonapp/mihon/commit/737fdbfbf0e4d401e0c5331c507267ae20e1ad24)
- Log source IDs and error types for failed video resolution without exposing exception messages, video URLs or credentials
- Add regression coverage for search cancellation, concurrent results, normalized retries, filters, pagination, empty states, and source suggestion caching

## [v0.23.0] - 2026-10-17
### Added

- Add persistent manga and anime library update retries for transient connection failures and HTTP 429/5xx responses, limited to two additional attempts per title and respecting source cooldowns, Retry-After and automatic update restrictions ([@b1ack0u7](https://github.com/b1ack0u7))
- Add smart manga downloads with request pacing and batch rests shared across all manga from the same source, automatic retries that honor server Retry-After headers, persistent waits, and source-wide pauses for unresolved Cloudflare challenges ([@b1ack0u7](https://github.com/b1ack0u7))
- Add Fast, Default and Slow download profiles, bounded manual timing and batch controls, a custom-settings indicator, and an action to restore the recommended configuration ([@b1ack0u7](https://github.com/b1ack0u7))
- Add per-source Retry and Open in WebView actions to sources that fail during global search, so a Cloudflare or other failure can be solved in the WebView and retried in place without losing the rest of the results, on both sides ([@b1ack0u7](https://github.com/b1ack0u7))

### Improved

- Coordinate library updates and download source operations through shared per-source pacing and cooldowns, with independent manga and anime state and no automatic retries while a Cloudflare challenge remains unresolved ([@b1ack0u7](https://github.com/b1ack0u7))
- Preserve network exception types and recognize wrapped DNS, offline, HTTP and Cloudflare errors, with clearer library update reports and an updated troubleshooting link ([@b1ack0u7](https://github.com/b1ack0u7))
- Translate all smart manga download settings, profiles, explanations and waiting notifications into Spanish ([@b1ack0u7](https://github.com/b1ack0u7))
- Cancel the queued download of an episode while it is being streamed and requeue it once the player closes, so an episode is no longer downloaded and played at the same time ([@b1ack0u7](https://github.com/b1ack0u7))

### Fixed

- Make chapter and episode synchronization transactional so a failed write cannot leave original entries, reading/watching progress, bookmarks or history deleted, and propagate failures instead of reporting an empty success ([@b1ack0u7](https://github.com/b1ack0u7))
- Cancel pending source requests when a library update is stopped and start already queued automatic downloads after an interrupted run, on both sides ([@b1ack0u7](https://github.com/b1ack0u7))
- Keep automatic download starts from releasing Cloudflare challenges, overriding manual pauses or retrying permanent errors; preserve pending anime downloads across connection loss and queue restoration ([@b1ack0u7](https://github.com/b1ack0u7))
- Separate manga and anime update notifications and error reports, distinguish entries with colliding database IDs, and make the anime download notification dismiss the correct group ([@b1ack0u7](https://github.com/b1ack0u7))
- Keep library update timestamps separate for manga and anime, record them only after successful runs, and avoid losing new-item counts when sources finish concurrently ([@b1ack0u7](https://github.com/b1ack0u7))
- Retry non-favorite anime seasons through their library parent and propagate transient source and Cloudflare failures from download discovery without changing the player's fallback behavior ([@b1ack0u7](https://github.com/b1ack0u7))
- Keep short manga download rests active so Android background-job batching does not delay the next chapter, preserve permanent errors during automatic resumption, and cancel scheduled resumes when downloads are manually paused or cleared ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix the Cloudflare bypass failing on sources that present a challenge, by detecting it through the official `cf-mitigated` header and the WebView's HTTP error callback instead of treating any 403/503 as a solvable challenge, on both sides. Ported from Mihon ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix ffmpeg-based anime downloads freezing indefinitely when the connection drops, by reconnecting on network errors and bailing out after 30 seconds of no I/O so the download retries instead of hanging ([@b1ack0u7](https://github.com/b1ack0u7))

### Other

- Add regression coverage for transactional synchronization, cancellation, notifications, retry persistence and limits, source coordination, automatic download starts and error diagnostics ([@b1ack0u7](https://github.com/b1ack0u7))

## [v0.22.0] - 2026-08-18
### Improved

- Carry reading/watching history over when migrating an entry, moving it onto the matching chapters/episodes of the new source and dropping the old entry's history so it no longer lingers as a duplicate in the History tab ([@b1ack0u7](https://github.com/b1ack0u7))

### Fixed

- Fix release builds crashing when a source responds with zstd-compressed content, by keeping the zstd classes that okhttp-zstd resolves through JNI from being stripped by R8 ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix the scrollbar drawing over the toolbar while scrolling the anime entry screen, by insetting the fast scroller below the app bar as the manga screen already did ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix the anime entry screen ignoring selection mode: pressing back now clears the episode selection instead of leaving the screen, and the play button and pull-to-refresh hide and disable while episodes are selected, matching the manga screen ([@b1ack0u7](https://github.com/b1ack0u7))

### Other

- Rebuild an entry's selection against its full episode/chapter list instead of the filtered view, so selecting an item while a filter is active no longer narrows the backing list, on both sides ([@b1ack0u7](https://github.com/b1ack0u7))

## [v0.21.0] - 2026-08-08
### Added

- Add a "Similar Titles" row to anime and manga entry screens, combining recommendations from AniList, MyAnimeList and MangaUpdates with related titles from the entry's own source; can be turned off under Settings → Browse ([@b1ack0u7](https://github.com/b1ack0u7))
- Collapse chapter and episode lists to the first 10 entries, with a per-side toggle under Settings → Appearance → Title screens to always show the full list ([@b1ack0u7](https://github.com/b1ack0u7))

### Improved

- Complete the Spanish translation, filling in 46 strings and 10 plurals that had no `es` entry ([@b1ack0u7](https://github.com/b1ack0u7))
- Show library update progress in a bar across the library and updates tabs, with a summary message when the run ends ([@b1ack0u7](https://github.com/b1ack0u7))
- Stop the download queue from waking up constantly while idle, cutting its battery use ([@b1ack0u7](https://github.com/b1ack0u7))
- Speed up chapter downloads by scanning the chapter folder once instead of twice per page ([@b1ack0u7](https://github.com/b1ack0u7))
- Speed up queueing chapters and episodes by listing the download folder once instead of per entry ([@b1ack0u7](https://github.com/b1ack0u7))
- Redraw the download notification only when progress moves, and at most five times a second ([@b1ack0u7](https://github.com/b1ack0u7))
- Restore the download queue on startup with one database query per entry, off the main thread ([@b1ack0u7](https://github.com/b1ack0u7))
- Fetch anime details and episodes in a single request on sources that support it, in parallel otherwise ([@b1ack0u7](https://github.com/b1ack0u7))
- Stop the anime entry screen from making two overlapping requests for details and episodes ([@b1ack0u7](https://github.com/b1ack0u7))
- Stop rewriting chapters and episodes that did not change during a library update ([@b1ack0u7](https://github.com/b1ack0u7))
- Match chapters and episodes against the database by lookup instead of scanning the whole list, so syncing no longer slows down as the count grows ([@b1ack0u7](https://github.com/b1ack0u7))
- Stop the library update from announcing every entry twice to the notification system ([@b1ack0u7](https://github.com/b1ack0u7))

### Fixed

- Fix chapter and episode upload dates being overwritten by the time of the last library refresh ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix new episodes never being queued for download after an anime library update ([@b1ack0u7](https://github.com/b1ack0u7))
- Stop a scheduled anime library update from starting on top of a manual one still running ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix "Library last updated" being stamped when the update started rather than when it finished ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix the status bar and navigation bar being see-through in the reader while the controls were on screen ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix a band of empty space, as tall as the status bar, between the Anime/Manga tabs and the updates list ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix the scrollbar jumping around while scrolling the entry screens, now measured in list items. Ported from Mihon ([@anirudhn](https://github.com/anirudhn)) ([mihon#2304](https://github.com/mihonapp/mihon/pull/2304)) and carried over to the grid variant the anime screen uses ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix the scrollbar never appearing when the system animator duration scale is turned off. Ported from Mihon ([@anirudhn](https://github.com/anirudhn)) ([mihon#2398](https://github.com/mihonapp/mihon/pull/2398))
- Translate the subtitle "Palette" label and fix the word order of the tracker error message in Spanish ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix the app closing itself when opening a recently updated manga source, by bumping kotlinx-coroutines to 1.11.0 to match the extension repository ([@b1ack0u7](https://github.com/b1ack0u7))
- Show an error in the source listing instead of closing the app when an extension is built against a newer library than the app ships, on both sides ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix an episode being marked as downloaded when the download left only an incomplete temporary file ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix the download worker never ending on its own when the connection drops, on both the anime and manga sides ([@b1ack0u7](https://github.com/b1ack0u7))

### Other

- Remove an unused second copy of the episode download finalisation logic ([@b1ack0u7](https://github.com/b1ack0u7))

## [v0.20.1] - 2026-08-01
### Fixed

- Fix bottom sheets and the cover/image viewers running past the bottom of the screen under the navigation bar, now that the system no longer lays dialog windows out inside the system bars ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix the keyboard covering the input in the player dialogs, including the sleep timer's time picker ([@b1ack0u7](https://github.com/b1ack0u7))

## [v0.20.0] - 2026-08-01
### Added

- Added a description for the horizontal seek gesture setting ([@kenkoro](https://github.com/kenkoro)) ([#2224](https://github.com/aniyomiorg/aniyomi/pull/2224))
- Added an http server for use in extensions ([@Secozzi](https://github.com/Secozzi)) ([#2348](https://github.com/aniyomiorg/aniyomi/pull/2348))
- Added support for thumbnail preview when seeking ([@Secozzi](https://github.com/Secozzi)) ([#2343](https://github.com/aniyomiorg/aniyomi/pull/2343))
- Add torrent streaming support ([@Secozzi](https://github.com/Secozzi)) ([#2346](https://github.com/aniyomiorg/aniyomi/pull/2346))
- Automatically switch to the next server when playback stalls, with a configurable wait time in the player settings ([@b1ack0u7](https://github.com/b1ack0u7))
- Show the current server and the countdown to the next one in the player loading overlay ([@b1ack0u7](https://github.com/b1ack0u7))
- Support extension repositories in the index_v2 format, falling back to the legacy format ([@b1ack0u7](https://github.com/b1ack0u7))
- Support extensions built against extensions-lib 1.6 ([@b1ack0u7](https://github.com/b1ack0u7))

### Changed

- The app now uses its own application ID, so it installs next to official Aniyomi instead of replacing it. The two do not share data — move over by exporting a backup from one and restoring it in the other ([@b1ack0u7](https://github.com/b1ack0u7))
- Update checks now look at this fork's releases instead of upstream's ([@b1ack0u7](https://github.com/b1ack0u7))
- Version numbers now use three components (major.minor.patch) instead of four ([@b1ack0u7](https://github.com/b1ack0u7))

### Improved

- Fetch manga details and chapters in a single request on sources that support it, so refreshing a title is faster and hits the source less ([@b1ack0u7](https://github.com/b1ack0u7))
- Upgrade OkHttp and several native libraries towards 16 KB page size support on Android 15+; three libraries are still pending ([@b1ack0u7](https://github.com/b1ack0u7))

### Fixed

- Swapped keyEvent listeners for left and right keyboard arrow keys as they were swapped in the code causing the opposite of the desired behavior([@alphastark](https://github.com/alphastark)) ([#2219](https://github.com/aniyomiorg/aniyomi/pull/2219))
- Fix some malformed translated strings that made the player quit when Aniskip was enabled ([@686udjie](https://github.com/686udjie)) ([#2217](https://github.com/aniyomiorg/aniyomi/pull/2217))
- Apply the YUV420P option only when decoding in software, where it actually works; with hardware decoding it was dropped by the player after paying a copy for every frame ([@b1ack0u7](https://github.com/b1ack0u7))
- Fix video quality order coming out wrong on sources that use the legacy video list, which was being sorted twice ([@b1ack0u7](https://github.com/b1ack0u7))
- Stop the update check from offering an older release as an update, or failing outright when the installed version has more components than the release tag ([@b1ack0u7](https://github.com/b1ack0u7))

## [v0.18.1.2] - 2025-10-28
### Fixed

- Fix Hosters feature detection (again) ([@hollowshiroyuki](https://github.com/hollowshiroyuki)) ([#2216](https://github.com/aniyomiorg/aniyomi/pull/2216))

## [v0.18.1.1] - 2025-10-26
### Fixed

- Fix source Seasons/Hosters feature detection ([@hollowshiroyuki](https://github.com/hollowshiroyuki)) ([#2195](https://github.com/aniyomiorg/aniyomi/pull/2195))
- Fix shared download cache messing up downloaded episodes detection ([@choppeh](https://github.com/choppeh)) ([#2184](https://github.com/aniyomiorg/aniyomi/pull/2184))
- Fix Shikimori anime tracking ([@danya140](https://github.com/danya140)) ([#2205](https://github.com/aniyomiorg/aniyomi/pull/2205))

### Improved

- Make volume gesture the same sensitivity as brightness ([@jmir1](https://github.com/jmir1))

## [v0.18.1.0] - 2025-10-02
### Fixed

- Fix list view resetting scroll upon exiting child ([@quickdesh](https://github.com/quickdesh)) ([#1982](https://github.com/aniyomiorg/aniyomi/pull/1982))
- Fix episode number parsing ([@Secozzi](https://github.com/Secozzi)) ([#2096](https://github.com/aniyomiorg/aniyomi/pull/2096))
- Fix tracking menu not opening on add to library ([@Secozzi](https://github.com/Secozzi)) ([#2098](https://github.com/aniyomiorg/aniyomi/pull/2098))
- Fix stop/continue anime download button ([@Secozzi](https://github.com/Secozzi)) ([#2099](https://github.com/aniyomiorg/aniyomi/pull/2099))
- Fix creating/restoring backups between mihon and aniyomi ([@Secozzi](https://github.com/Secozzi)) ([#2117](https://github.com/aniyomiorg/aniyomi/pull/2117))

### Added

- Add support for new parameters from ext lib 16 ([@quickdesh](https://github.com/quickdesh)) ([#1982](https://github.com/aniyomiorg/aniyomi/pull/1982))
- Add player settings to the main settings screen ([@jmir1](https://github.com/jmir1)) ([#2081](https://github.com/aniyomiorg/aniyomi/pull/2081))
- Add seasons support ([@Secozzi](https://github.com/Secozzi)) ([#2095](https://github.com/aniyomiorg/aniyomi/pull/2095))

## [v0.18.0.1] - 2025-07-06
### Fixed

- Fix crash on migration ([@Secozzi](https://github.com/Secozzi)) ([#2079](https://github.com/aniyomiorg/aniyomi/pull/2079))

## [v0.18.0.0] - 2025-07-05
### Added

- Set mpv's media-title property ([@Secozzi](https://github.com/Secozzi)) ([#1672](https://github.com/aniyomiorg/aniyomi/pull/1672))
- Add mpvKt to external players ([@Secozzi](https://github.com/Secozzi)) ([#1674](https://github.com/aniyomiorg/aniyomi/pull/1674))
- Add video filters ([@abdallahmehiz](https://github.com/abdallahmehiz)) ([#1698](https://github.com/aniyomiorg/aniyomi/pull/1698))
- Show hours and minutes in relative time strings ([@jmir1](https://github.com/jmir1)) ([`1f3be7b`](https://github.com/aniyomiorg/aniyomi/commit/1f3be7b523136039b3b60213f2cee7959a9367d7))
  - Fix some issues with relative date calculations ([@jmir1](https://github.com/jmir1)) ([`03e1ecd`](https://github.com/aniyomiorg/aniyomi/commit/03e1ecd75edd2ea15dc8732ffeab32c6af26b202))
- Add better auto sub select ([@Secozzi](https://github.com/Secozzi)) ([#1706](https://github.com/aniyomiorg/aniyomi/pull/1706))
- Copy the file location when using ext downloader ([@quickdesh](https://github.com/quickdesh)) ([#1758](https://github.com/aniyomiorg/aniyomi/pull/1758))
- Replace player with mpvKt ([@Secozzi](https://github.com/Secozzi)) ([#1834](https://github.com/aniyomiorg/aniyomi/pull/1834), [#1855](https://github.com/aniyomiorg/aniyomi/pull/1855), [#1859](https://github.com/aniyomiorg/aniyomi/pull/1859), [#1860](https://github.com/aniyomiorg/aniyomi/pull/1860))
  - Move player preferences to separate section ([@Secozzi](https://github.com/Secozzi)) ([#1819](https://github.com/aniyomiorg/aniyomi/pull/1819))
- Implement video hosters ([@Secozzi](https://github.com/Secozzi)) ([#1892](https://github.com/aniyomiorg/aniyomi/pull/1892))
- Add size slider for the "List Display" Mode ([@MavikBow](https://github.com/MavikBow)) ([#1906](https://github.com/aniyomiorg/aniyomi/pull/1906))
  - Make the default list a set size and make browse list scale ([@MavikBow](https://github.com/MavikBow)) ([#1914](https://github.com/aniyomiorg/aniyomi/pull/1914))
- Allow negative brightness values (dimming) ([@jmir1](https://github.com/jmir1)) ([#1915](https://github.com/aniyomiorg/aniyomi/pull/1915))
- Add new lua functions for custom buttons ([@Secozzi](https://github.com/Secozzi)) ([#1980](https://github.com/aniyomiorg/aniyomi/pull/1980))
- Use timestamps provided by extensions ([@Secozzi](https://github.com/Secozzi)) ([#1983](https://github.com/aniyomiorg/aniyomi/pull/1983))
- Add titles to player sheets + consistency with More sheet ([@quickdesh](https://github.com/quickdesh)) ([#2015](https://github.com/aniyomiorg/aniyomi/pull/2015))
- Add script & script-opts editor to player settings ([@Secozzi](https://github.com/Secozzi)) ([#2019](https://github.com/aniyomiorg/aniyomi/pull/2019))

### Improved

- Show "Now" instead of "0 minutes ago" ([@Secozzi](https://github.com/Secozzi)) ([#1715](https://github.com/aniyomiorg/aniyomi/pull/1715))
- Add headers when using 1dm as external player ([@Secozzi](https://github.com/Secozzi)) ([#2032](https://github.com/aniyomiorg/aniyomi/pull/2032))

### Fixed

- Fix enhanced tracking for jellyfin ([@Secozzi](https://github.com/Secozzi)) ([#1656](https://github.com/aniyomiorg/aniyomi/pull/1656), [#1658](https://github.com/aniyomiorg/aniyomi/pull/1658))
- Use different status strings for anime trackers ([@jmir1](https://github.com/jmir1)) ([`74b32a3`](https://github.com/aniyomiorg/aniyomi/commit/74b32a3a0b323ed2f6f7929e131dcb4901e7bf9b))
- Fix Shikimori tracking for anime ([@jmir1](https://github.com/jmir1)) ([`58817c7`](https://github.com/aniyomiorg/aniyomi/commit/58817c724e2808072ff273329cee261d12084927))
- Group updates by date and not time ([@jmir1](https://github.com/jmir1)) ([`c83ebf3`](https://github.com/aniyomiorg/aniyomi/commit/c83ebf322f48d41ca1ad0105262160ecb7cde991))
- Fix airing time not showing ([@Secozzi](https://github.com/Secozzi)) ([#1720](https://github.com/aniyomiorg/aniyomi/pull/1720))
- Don't invalidate anime downloads on startup ([@Secozzi](https://github.com/Secozzi)) ([#1753](https://github.com/aniyomiorg/aniyomi/pull/1753))
- Fix hidden categories getting reset after delete/reorder ([@cuong-tran](https://github.com/cuong-tran)) ([#1780](https://github.com/aniyomiorg/aniyomi/pull/1780))
- Fix episode progress not being saved and duplicate tracks ([@perokhe](https://github.com/perokhe)) ([#1784](https://github.com/aniyomiorg/aniyomi/pull/1784), [#1785](https://github.com/aniyomiorg/aniyomi/pull/1785))
- Fix subtitle select not matching two letter language codes ([@Secozzi](https://github.com/Secozzi)) ([#1805](https://github.com/aniyomiorg/aniyomi/pull/1805))
- Fix potential intent extra npe ([@quickdesh](https://github.com/quickdesh)) ([#1816](https://github.com/aniyomiorg/aniyomi/pull/1816))
- Fix history date header duplication ([@quickdesh](https://github.com/quickdesh)) ([#1817](https://github.com/aniyomiorg/aniyomi/pull/1817))
- Fix migrations not getting context correctly ([@Secozzi](https://github.com/Secozzi)) ([#1820](https://github.com/aniyomiorg/aniyomi/pull/1820))
- Fix various issues due to replacing the player with mpvKt
  - Fix gesture seeking not seeking to start and end ([@perokhe](https://github.com/perokhe)) ([#1865](https://github.com/aniyomiorg/aniyomi/pull/1865))
  - Fix crash when opening player settings in tablet ui ([@Secozzi](https://github.com/Secozzi)) ([#1868](https://github.com/aniyomiorg/aniyomi/pull/1868))
  - Fix episode list in player not respecting filters & crash when exiting while stuff is loading ([@Secozzi](https://github.com/Secozzi)) ([#1869](https://github.com/aniyomiorg/aniyomi/pull/1869))
  - Fix episode being marked as seen at start ([@perokhe](https://github.com/perokhe)) ([#1871](https://github.com/aniyomiorg/aniyomi/pull/1871))
  - Fix player not being paused when loading tracks after changing quality ([@Secozzi](https://github.com/Secozzi)) ([#1878](https://github.com/aniyomiorg/aniyomi/pull/1878))
  - Fix lag when toggling player ui ([@Secozzi](https://github.com/Secozzi)) ([#1887](https://github.com/aniyomiorg/aniyomi/pull/1887))
  - Fix audio selection not working on external audio tracks ([@Secozzi](https://github.com/Secozzi)) ([#1901](https://github.com/aniyomiorg/aniyomi/pull/1901))
  - Reset "hide player controls time" when pressing custom button ([@Secozzi](https://github.com/Secozzi)) ([#1902](https://github.com/aniyomiorg/aniyomi/pull/1902))
  - Don't unpause on share and save ([@Secozzi](https://github.com/Secozzi)) ([#1905](https://github.com/aniyomiorg/aniyomi/pull/1905))
  - Fix player pausing with gesture seek ([@perokhe](https://github.com/perokhe)) ([#1916](https://github.com/aniyomiorg/aniyomi/pull/1916))
  - Fix potential npe issues with mpv-lib ([@Secozzi](https://github.com/Secozzi)) ([#1921](https://github.com/aniyomiorg/aniyomi/pull/1921))
  - Dismiss chapter sheet on chapter select ([@Secozzi](https://github.com/Secozzi)) ([#1976](https://github.com/aniyomiorg/aniyomi/pull/1976))
  - Fix some issues caused by [`10e28cc`](https://github.com/aniyomiorg/aniyomi/commit/10e28cc4092758cf38d27cc14aadf539698738f2) ([@Secozzi](https://github.com/Secozzi)) ([#1981](https://github.com/aniyomiorg/aniyomi/pull/1981))
  - Fix npe issue caused in player controls ([@Secozzi](https://github.com/Secozzi)) ([#1986](https://github.com/aniyomiorg/aniyomi/pull/1986))
- Replace some manga strings with respective anime strings ([@perokhe](https://github.com/perokhe)) ([#1864](https://github.com/aniyomiorg/aniyomi/pull/1864))
- Open correct tab from extension update notifications ([@jmir1](https://github.com/jmir1)) ([`161471d`](https://github.com/aniyomiorg/aniyomi/commit/161471d94a2350c0c983eeeccd3b7ac0dc66d429))
- Fix sub-auto not loading all external subtitle files ([@perokhe](https://github.com/perokhe)) ([#1866](https://github.com/aniyomiorg/aniyomi/pull/1866))
- Fix `ALSearchItem.format` nullability ([@Secozzi](https://github.com/Secozzi)) ([#1910](https://github.com/aniyomiorg/aniyomi/pull/1910))
- Don't format mpv preferences ([@Secozzi](https://github.com/Secozzi)) ([#1939](https://github.com/aniyomiorg/aniyomi/pull/1939))
- Prevent crash on app death when watching in external player ([@Secozzi](https://github.com/Secozzi)) ([#1945](https://github.com/aniyomiorg/aniyomi/pull/1945))
- Don't run unnecessary stuff when exiting the player ([@Secozzi](https://github.com/Secozzi)) ([#1961](https://github.com/aniyomiorg/aniyomi/pull/1961))
- Fix some downloader issues ([@Secozzi](https://github.com/Secozzi)) ([#1964](https://github.com/aniyomiorg/aniyomi/pull/1964))
  - Fix downloader not working for certain types of tracks & duration sometimes not being logged ([@Secozzi](https://github.com/Secozzi)) ([#2001](https://github.com/aniyomiorg/aniyomi/pull/2001))
- Fix some issues with intro skip length ([@jmir1](https://github.com/jmir1)) ([`72cac57`](https://github.com/aniyomiorg/aniyomi/commit/72cac57d8e66366cbc0f3106eb351c82250c460b), [`25dd3ea`](https://github.com/aniyomiorg/aniyomi/commit/25dd3ea69fb217de7b0485c29e4a9b970737fd45))
- Force clipboard to use UI thread when copying path for external players ([@quickdesh](https://github.com/quickdesh)) ([#1994](https://github.com/aniyomiorg/aniyomi/pull/1994))
- Use application directory for storing files used by mpv ([@Secozzi](https://github.com/Secozzi)) ([#1995](https://github.com/aniyomiorg/aniyomi/pull/1995))
- Update backup warning string (follow Mihon) ([@cuong-tran](https://github.com/cuong-tran)) ([#2012](https://github.com/aniyomiorg/aniyomi/pull/2012))
- Fix issues with episode deletion & more ([@quickdesh](https://github.com/quickdesh)) ([#2017](https://github.com/aniyomiorg/aniyomi/pull/2017))
- Fix vertical slider width issues and shift boost volume value to slider ([@quickdesh](https://github.com/quickdesh)) ([#2018](https://github.com/aniyomiorg/aniyomi/pull/2018))
- Fix MyAnimeList login ([@choppeh](https://github.com/choppeh)) ([#2035](https://github.com/aniyomiorg/aniyomi/pull/2035))
- Call sort methods for videos and hosters ([@cuong-tran](https://github.com/cuong-tran)) ([#2058](https://github.com/aniyomiorg/aniyomi/pull/2058))
- Invalidate preferred languages in settings ([@Secozzi](https://github.com/Secozzi)) ([#2075](https://github.com/aniyomiorg/aniyomi/pull/2075))
- Fix crash when using sort by airing time ([@quickdesh](https://github.com/quickdesh)) ([#2076](https://github.com/aniyomiorg/aniyomi/pull/2076))

### Other

- Merge from mihon until 0.16.5 ([@Secozzi](https://github.com/Secozzi)) ([#1663](https://github.com/aniyomiorg/aniyomi/pull/1663))
  - Merge until latest mihon commits ([@Secozzi](https://github.com/Secozzi)) ([#1693](https://github.com/aniyomiorg/aniyomi/pull/1693))
  - Merge until latest mihon commits (v0.17.0) ([@Secozzi](https://github.com/Secozzi)) ([#1804](https://github.com/aniyomiorg/aniyomi/pull/1804))
  - Merge until latest mihon commits (v0.18.0) ([@Secozzi](https://github.com/Secozzi)) ([#1863](https://github.com/aniyomiorg/aniyomi/pull/1863))
- Remove ACRA crash report analytics ([@jmir1](https://github.com/jmir1)) ([`d3c6a15`](https://github.com/aniyomiorg/aniyomi/commit/d3c6a159d82ca239c10e8f5822c3b2046c5545f2), [`5ae35c8`](https://github.com/aniyomiorg/aniyomi/commit/5ae35c891b90ae927200185641240280effaf667))

## [v0.16.4.3] - 2024-07-01
### Fixed

- Fix extensions disappearing due to errors with the ClassLoader ([@jmir1](https://github.com/jmir1)) ([`959f84a`](https://github.com/aniyomiorg/aniyomi/commit/959f84ab41859f90c458c076d83d363ae086e47f))

## [v0.16.4.2] - 2024-07-01
### Fixed

- Hotfix to eliminate all proguard issues causing errors and crashes ([@jmir1](https://github.com/jmir1)) ([`a8cd723`](https://github.com/aniyomiorg/aniyomi/commit/a8cd7233dfdf26c98ff86b1871a7ac5774379b5e), [`a7644c2`](https://github.com/aniyomiorg/aniyomi/commit/a7644c268153fc0b9f10c27202591f960c6f6384), [`5045fa1`](https://github.com/aniyomiorg/aniyomi/commit/5045fa18ce5a1faa2130f1a33609e43d8453f078))

## [v0.16.4.1] - 2024-07-01
### Fixed

- Hotfix release to address errors with extensions ([@jmir1](https://github.com/jmir1)) ([`98d2528`](https://github.com/aniyomiorg/aniyomi/commit/98d252866e17beba7d9a4d094797e23c05ead6c1))

## [v0.16.4.0] - 2024-07-01
### Fixed

- Fix pip not broadcasting intent in A14+ ([@quickdesh](https://github.com/quickdesh)) ([#1603](https://github.com/aniyomiorg/aniyomi/pull/1603))
- Fix advanced player settings crash in android ≤ 10 ([@perokhe](https://github.com/perokhe)) ([#1627](https://github.com/aniyomiorg/aniyomi/pull/1627))

### Improved

- Hide the skip intro button if the skipped amount == 0 ([@abdallahmehiz](https://github.com/abdallahmehiz)) ([#1598](https://github.com/aniyomiorg/aniyomi/pull/1598))

### Other

- Merge from mihon until mihon 0.16.2 ([@Secozzi](https://github.com/Secozzi)) ([#1578](https://github.com/aniyomiorg/aniyomi/pull/1578))
  - Merge from mihon until 0.16.4 ([@Secozzi](https://github.com/Secozzi)) ([#1601](https://github.com/aniyomiorg/aniyomi/pull/1601))
