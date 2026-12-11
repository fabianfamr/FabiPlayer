# Changelog

All notable changes to FabiPlayer will be documented in this file.

## [0.9.13] - 2026-12-11

### Fixed
- **Queue sheet layout reset & compilation fix:** Switched the queue overlay reset key in `UnifiedPlayerSheetV2` to use live window dimensions (`screenWidthPx` and `screenHeightPx`), fixing the release build failure and ensuring the queue sheet recalculates height accurately after screen rotation.

## [0.9.12] - 2026-12-10

### Fixed
- **Consistent navigation bar and side rail behavior:** Switched adaptive layout and navigation rail checks to use live window bounds (`LocalWindowInfo`) instead of `LocalConfiguration.current`, ensuring vertical tablets keep the bottom navigation bar consistently across Home, Search, and Library without switching layouts between tabs.
- **Aligned adaptive player and genre grid breakpoints:** Updated the full player, floating player sheet, and genre grid spacing to share the same live window size detection across orientation changes.
- **Initial bottom bar hide transition:** Added a fallback measured height for the floating bottom navigation bar so its hide offset is accurate on the very first frame.

## [0.9.11] - 2026-12-04

### Changed
- **Current-version changelog ("What's New"):** Opening the changelog now displays a centered dialog focused on the current version's release notes, with a button at the end to open the complete version history and Back/Close navigation controls.
- **Balanced Home layout across orientations:** Unified the Home hero layout across vertical and horizontal orientations, placed *Tu Mix* side by side with the collage on wide portrait tablets, tightened vertical phone hero spacing, and computed collage layouts synchronously so rotating does not flash empty or leave excessive vertical gaps.

## [0.9.10] - 2026-12-03

### Fixed
- **Lyrics Settings section dividers:** Fixed subsection layout stacking in *Lyrics Settings* so section titles and dividers appear cleanly above each card group.
- **Player Theme vs. global now-playing colors:** Selecting *System Dynamic* under *Settings → Appearance → Now Playing → Player Theme* now uses the actual system dynamic palette instead of being overridden when *Use now playing colors across the app* is enabled, and now applies consistently across player toggles, embedded queue, artist picker, and audio output sheets.
- **Color transition consistency:** Light/Dark and Default/AMOLED theme switches now apply immediately instead of waiting for color-transition delays, system bar icon contrast tracks the animated surface color, and the transition duration slider rounds cleanly to exact step milliseconds.

## [0.9.9] - 2026-12-03

### Changed
- **Richer large-screen Home layout:** Rebalanced the horizontal *Tu Mix* hero and expanded its collage to 10 shapes on wide screens, scaled *Recently Played* pills dynamically to fill available horizontal width, and increased *Recently Added* preview capacity.
- **Instant directory scanning & browsing:** Removed redundant blocking FUSE filesystem scans and background count jobs in the folder explorer, switched index building to a single MediaStore query with two-pass aggregation, and eliminated main-thread directory checks and heavy path canonicalization.
- **Faster song & library loading:** Reused the reactive cached directory filter across repository queries, read genres directly from MediaStore columns on Android 11+ without N+1 queries, omitted unused lyrics blobs from paginated song cursors, fast-skipped disabled folder artist artwork lookups, added a pure-ASCII fast path for metadata normalization, and combined library map/list transformations onto a single background dispatch.

## [0.9.8] - 2026-12-02

### Changed
- **Two-column horizontal Full Player:** Added a side-by-side landscape layout showing album artwork and playback controls on the left alongside lyrics or the playback queue on the right, with compact-height controls to prevent clipping on phones.
- **Two-column Album & Playlist Details:** Wide and landscape screens now show cover art, metadata, and playback/edit actions on the left with the track list in a dedicated scrollable panel on the right.
- **Readable wide-screen proportions:** Centered and constrained maximum content width (`760.dp`) across Settings, About, Accounts, Updates, Equalizer, Lyrics Settings, Recently Played, Artist Detail, and Genre Detail to avoid awkward edge-to-edge stretching.
- **Streamlined player & library:** Removed audio bookmark controls, quick actions, and unused screens.

## [0.9.7] - 2026-12-02

### Fixed
- **Lyrics translation cache stability:** Preserved cached translations across app updates, minor timestamp/romanization adjustments, and media ID shifts, and stopped batch translation loops cleanly after consecutive network errors.
- **Synced lyrics preservation:** Prevented static plain-text copies from shadowing or overwriting synchronized lyrics during database saves, disk cache refreshes, tag scans, and library syncs.
- **Gradient Sweep pacing:** Calibrated fallback line sweep pacing and playback time interpolation so synced highlights advance evenly with the audio.

## [0.5.0] - 2026-11-25

### Added
- **FabiPlayer rebrand & GitHub-only distribution:** Renamed the app to **FabiPlayer** (`com.fabian.player`), removed F-Droid distribution/metadata, and switched both Stable and Alpha update channels to GitHub Releases (`github.com/fabianfamr/FabiPlayer`).
- **AI lyrics translation + target-language phonetics together:** Added on-demand and optional automatic line-by-line lyrics translation using Gemini (`gemini-3.8-flash`) or the free translator fallback, showing the original lyric line on top, target-language phonetics (for Russian, Japanese, Korean, etc., adapted to how the user's language pronounces them) in the middle, and the translated line directly underneath (including Latin-to-Latin pairs such as Spanish ↔ French/English). Added Russian (`ru`) target language support, visibility switches in *Settings → Lyrics*, and improved readability/contrast on stacked lines.
- **Smooth app-wide album art theme transitions:** Enabled *"Use now playing colors across the app"* by default and added animated color-scheme transitions across the full interface, plus a configurable transition duration slider (`1.0s` to `4.0s`) in *Settings → Appearance*.
- **Tablet & large-screen compatibility:** Added `<supports-screens>` and optional hardware `<uses-feature>` declarations in `AndroidManifest.xml`, enabled universal APK / `x86_64` ABI support, and constrained full-screen lyrics width (`760.dp`) on wide tablet screens alongside existing adaptive navigation rail, multi-column album grids, and two-pane player layouts.
- **GitHub Actions Build & Release workflow:** Added `.github/workflows/build-and-release.yml` (JDK 21, automatic `keystore.properties` CI signing, version resolution from `gradle.properties`, universal `FabiPlayer-v<version>-release.apk` and `FabiPlayer-v<version>-debug.apk` release assets).

### Fixed
- **No unnecessary library rescans on reopen:** Persisted the `MediaStore` generation snapshot across app launches so reopening the app no longer triggers a library rescan unless audio files actually changed on the device.
- **Update asset ABI matching:** Fixed GitHub release asset selection so ABI-specific APKs for another architecture and `-debug.apk` artifacts are not selected by the in-app updater when picking universal or matching-ABI release APKs.
- Navidrome/Subsonic (including Gonic) and Jellyfin covers no longer hold up other artwork while a slow server answers. A cover download kept one of the threads that decode every image in the app until the server replied, even after its list item had scrolled away, so a burst of slow covers left the rest of the library on placeholders. Downloads now run off those threads and stop as soon as their cover leaves the screen, and a cover shown in several places at once is downloaded once instead of once per place ([#118](https://github.com/fabianfamr/FabiPlayer/issues/118)).

## [0.4.0] - 2026-10-17

### Added
- An Updates screen (Settings → Updates, also linked from Settings → About) that checks for new versions on a chosen channel: Stable pulls from F-Droid, Alpha from the GitHub prereleases built for every merged change. Same-channel updates download and install in the app; switching channels walks through backing up, downloading the other build, and uninstalling, since F-Droid and GitHub builds are signed with different keys. An optional daily check notifies when an update is available (on by default for alpha builds, off for F-Droid builds).
- Smart Mix composer that replaces the "Describe it" dialog. Describe a mix, adjust its energy and length, preview it, then play it, save it as a playlist, or use it as today's Daily Mix (with undo). It suggests mixes based on your library and listening habits and remembers recent requests. History can be cleared in Settings. Everything still runs offline.
- The offline mix engine handles more requests: include or exclude artists and genres, "rock but not metal", "only" requests, "like <playlist>", spelled-out decades, and mood words nobody listed by hand. It ranks results by your listening habits and keeps mixes varied. Songs without genre tags get a genre from their artist, using a bundled Wikidata (CC0) table.
- AMOLED theme preset with true-black surfaces.
- Lyrics settings screen with an adjustable lyrics font size.
- Multi-selection in Search for songs, albums, playlists, and genres.
- Optional swipe-to-skip on the mini player.
- Audio output picker in the player (phone speaker, wired, USB, or a Bluetooth device).
- Audio bookmarks are now part of backups, can be selected and deleted in bulk, and reconnect to their songs after a rescan, even when the scan gives their old song id to a different song.
- Excluded folders now open on their own screen, with a list of every audio folder.
- In-app licenses screen under About.
- Battery optimization exemption prompt in setup and Playback settings.
- "Show scrollbar" setting, grid view for the Playlists tab, and customizable sidebar shortcuts.
- Redesigned album and artist headers, segmented library lists, a new Stats screen with Heavy Rotation drill-down, and an animated splash.
- Playback speed in exact 0.05× steps from 0.25× to 3×, with − and + buttons, presets, and a typed value with two decimals. The same controls open from a new Speed button in the Next up queue, which is highlighted while the speed isn't 1× ([#145](https://github.com/fabianfamr/FabiPlayer/issues/145)).
- "Auto-play on skip" setting (Settings → Behavior, on by default): Next, Previous, and the mini player's swipe-to-skip start playback when you skip while paused.
- Hide library tabs you don't use from the Reorder library tabs sheet, and bring them back from its Hidden tabs group.
- Multi-selection on genre pages.
- Choose the app language from the setup welcome page.
- Five new Home collage patterns.
- The Next up queue follows the predictive back gesture on Android 14 and newer.

### Changed
- The playback service now runs the sleep timer. Duration timers no longer drift while audio offload lets the CPU sleep. End-of-track pauses exactly at the end of the song, even with crossfade on. Counted play restores your previous repeat mode.
- Shuffle All queues up to 10,000 songs instead of 500.
- On devices where audio offload stalls, playback falls back after 1.5 seconds instead of 4, and offload stays off until the next system update.
- Library tabs keep their scroll position when you come back to them.
- Better online lyrics matching for non-Latin titles.
- Settings search scrolls to the matching setting and highlights it once. It also finds the playback speed (with words like "podcast"), Auto-play on skip, crossfade duration, ReplayGain mode, the lyrics auto-hide delay, the artist parsing options, and Listening stats.
- The library toolbar animates between its Shuffle, New playlist, and folder modes, and the storage filter button is tinted while a filter is active.
- Sleep-timer sliders tick as you drag, and equalizer knobs no longer buzz continuously.
- Smoother player expand and collapse: the full player keeps its layout and the mini player stays aligned with its card, including next to the navigation rail.
- Navidrome/Subsonic logins accept server addresses typed without http:// or https://, using http for local and VPN hosts and https otherwise, as Jellyfin already did.
- Performance reports include library scan, metadata, and artwork timings.

### Fixed
- Navidrome/Subsonic and Jellyfin album artwork no longer gets stuck on the placeholder after a few songs. The player loaded cloud covers through the app's own artwork content provider, and concurrent loads could exhaust the image decoder slots that provider waited on, freezing every artwork load until the app restarted. Server error responses are also no longer cached as cover images, and concurrent cover downloads no longer corrupt each other's cache file ([#138](https://github.com/fabianfamr/FabiPlayer/issues/138)).
- System media controls can load album artwork through the app's artwork URI again. System UI reads that URI without connecting as a media controller, so it never received the per-track read grant and was refused on every track; privileged media surfaces (holders of `MEDIA_CONTENT_CONTROL`) may now open the artwork the session currently shows, while every other cover, and every other app, still needs the explicit grant. Stock Android fell back to the session bitmap, but System UIs without that fallback could show no artwork.
- Jellyfin playlists no longer go missing on Jellyfin 10.10 and newer, where playlists can hold mixed content and audio playlists are often reported without a media type.
- With crossfade on, queues longer than 200 songs no longer shrink to a 200-song window after a transition, and the shortened queue is no longer restored after the app is killed.
- Restoring a backup before the library scan finishes no longer drops songs from playlists. They are added back once the scan finds them, without undoing changes you made to those playlists in the meantime. Transition rules restored on another device now point at the right songs.
- Correctly accented titles such as "Château" or "CORAÇÃO" are no longer turned into garbled text during library scans. Libraries scanned by an earlier version are checked once after updating, so titles that were already garbled are repaired.
- Reordering the queue no longer flickers, and a swiped-away queue item no longer jumps back before it is removed.
- Metadata edits work on files that can only be written through the system's media permission. If saving the edited file is interrupted, the app keeps a full copy and restores the song instead of leaving it cut off.
- Songs whose files were already deleted can now be removed from the library.
- Empty library tabs no longer stay stuck on the loading placeholder.
- File info (bitrate, sample rate) no longer disappears when you toggle shuffle or repeat.
- Tracks no decoder can play now pause and show a message, instead of playing silence while the progress bar moves.
- The widget's "next up" artwork follows shuffle and repeat order.
- When a song from elsewhere is queued between playlist songs, it now gets the playlist's default transition. A song pair's custom transition only plays while the two songs are still next to each other, and shuffling no longer gives playlist transitions to a song you queued again by hand.
- The scrollbar no longer keeps outdated state or reserves space when the list can't scroll. The folder picker no longer lists folders that contain no audio.
- The "locate current song" button no longer appears in Liked for songs that aren't liked, or in Folders for folders that don't contain the current song.
- Back closes the settings search before leaving Settings.
- Kugou word-by-word lyrics get correct spacing. Plain lyrics no longer have romanization written into the text. Large Apple Music TTML files and `<smil>`-rooted TTML import correctly. Titles containing `$`, `#`, or `%` are no longer cut short when searching for lyrics.
- Recently Played hour labels follow the system 24-hour setting, and the Search filter chips are translated.
- Updated Netty to 4.2.28 for security fixes.
- Pressing back with the Now Playing screen or the Next up queue open inside a folder in the Folders tab now closes the player instead of leaving the folder ([#136](https://github.com/fabianfamr/FabiPlayer/issues/136)).
- Albums copied to the device while music was playing, while a library scan was running, or while the app was in the background no longer show only some of their songs. Syncs started by new files, pull-to-refresh, and Refresh library no longer wait up to about 15 minutes for playback to stop, and changes that arrive during a scan get a follow-up scan ([#126](https://github.com/fabianfamr/FabiPlayer/issues/126)).
- Listening Stats are easier to find: the Home card is always shown, with loading and "No listening data yet" states, and the Home menu button opens a sidebar with a Listening Stats shortcut ([#142](https://github.com/fabianfamr/FabiPlayer/issues/142)).
- Previous goes back to the previous song during the first 10 seconds of a track. After 3 seconds it used to restart the current song.
- Adding songs to a playlist or creating one no longer breaks library sorting, search, album colours, the seek bar, and the sleep timer until the app restarts.
- Closing the player that opens audio files from other apps no longer breaks library sorting, search, album colours, the seek bar, and the sleep timer in the app until it restarts.
- Closing the app while music keeps playing no longer splits the current song's listening session in your stats.
- Reordering a playlist no longer removes songs that are currently unavailable (excluded folder, unmounted storage, signed-out server, or not scanned yet). Deleting a playlist or removing songs from it also removes their saved transition rules.
- Deleting several selected playlists in Library or Search asks for confirmation first. Select all in Liked selects every liked song, not only the ones loaded so far.
- The Songs tab's locate button works again, Locate on Liked scrolls to the playing song's place in the Liked list, and Locate no longer moves the neighbouring tab. The Folders locate button keeps working after moving between folders, and the Library header and back handling follow the tab on screen during fast swipes.
- Rapid next/previous taps in the full player no longer land on an intermediate song or stall the album carousel, and the player colours keep up. Paging the carousel with TalkBack, Switch Access, the keyboard, or a mouse wheel changes the song again.
- The full player's album carousel no longer keeps re-measuring on every frame after it scrolls to another song.
- The full player no longer keeps redrawing on every frame after you pause it, which wasted battery while it sat paused.
- A paused full player also stops animating its flat progress wave out of sight, which kept the app busy on every screen refresh.
- Pulling the Next up queue down from its list and back up brings it back with your finger.
- Widget controls no longer flash a placeholder notification or drop the paused media notification after the app is swiped away. The main widget follows the album palette like the other widgets.
- Library scans no longer extract embedded artwork from poorly tagged files or log per-file tag details.
- Public IPv6 servers are no longer treated as local, so they no longer skip the HTTPS requirement; .home and .internal hosts count as local. Cloud streaming and offline downloads accept .ogg, .webm, .mka, and .3gp files served with video/ or application/ content types.
- The setup wizard's Next button stays above the navigation bar, and setup pages scroll on short screens and with large font sizes. Changing the app language also updates text from background work, such as backup restore progress.
- Stats weekday, month, and "Week N" labels, library sort options, collage pattern names, the bottom navigation labels, and the message shown when cloud downloads start follow the app language.
- Song counts, listening durations, and "time ago" labels are translated, with each language's plural forms (for example Russian 2 песни and 5 песен). Zero songs reads "0 Songs" instead of "0 Song".
- Lyrics sheet: square corners at rest, a loading skeleton, and the options sheet stays below the status bar.
- The playlist options sheet scrolls on small screens and in landscape, so Export stays reachable. The New playlist dialog opens with the keyboard ready, creates the playlist on Done, and ignores names made only of spaces.
- Multi-selection sheets no longer clip long translated labels, and the genre header keeps its size after rotation.
- Home and Audio bookmarks restore their scroll position when you come back to them.
- Equalizer sliders no longer draw dark fills while the equalizer is off, and checked switches in the sort sheet are readable.
- The cover editor shows a music-note placeholder instead of a broken-image icon when artwork can't be loaded.
- The playing song's scrolling title in song lists fades with its row highlight.
- The screen revealed by a predictive back gesture is dimmed every time, not only every other time after a cancelled gesture.

## [0.3.0] - 2026-08-15

### Added
- Optional ListenBrainz scrobbling, disabled by default. Connect a ListenBrainz account with a user token from the Accounts screen; listens that reach the ListenBrainz threshold (4 minutes or half the track, whichever is lower) queue offline and submit with retry, with per-source toggles for local files, Subsonic, and Jellyfin playback. Now-playing status is reported while scrobbling is enabled, and disconnecting deletes any queued listens. An optional custom server URL scrobbles to self-hosted ListenBrainz-compatible servers such as Maloja instead of listenbrainz.org.
- Offline downloads for Navidrome/Subsonic and Jellyfin tracks, with per-track progress, retry/removal actions, album downloads, app-private storage, and transparent local playback when a download is available, plus a dedicated download management screen.
- On-demand MusicBrainz enrichment with ranked result selection and local recording, release, and artist identifiers. Existing metadata is preserved except for missing or unknown values.
- Translations for twelve languages with an in-app language picker, including Turkish and Simplified Chinese (`zh-rCN`). The selected language now also applies to the login and external player screens.
- Audio bookmarks for saving your place inside long tracks such as mixes, audiobooks, and DJ sets.
- Offline natural-language playlist creation: describe the playlist you want and it is built locally, with no network calls.
- Passphrase-protected backups.
- Search in Settings, so a toggle can be found without digging through categories.
- Tempo-matched crossfades and smoother play/pause transitions.
- Opt-in performance recorder for debugging lag reports.

### Changed
- Listening-stats hour labels follow the system 12/24-hour clock format.
- Cached album art is size-capped and artwork extraction is skipped during library scans, reducing memory use and scan time.
- Alpha releases are skipped for docs-only and CI-only changes; the standalone phone APK workflows were dropped in favour of alpha releases.

### Fixed
- Cloud artwork now reaches media notifications, the lock screen, and external media controllers.
- Offline download cancellation races that could leave partial files or stuck progress.
- Restored queues no longer keep dead local proxy links.
- Cloud streams that cannot be resolved now surface a clear error instead of failing silently.
- Synced embedded lyrics are preferred, and the lyrics API rate limiter no longer throttles valid requests.
- Shuffle changes stay in sync with the media session.
- Folder filters stay in sync with the library, and comma-separated genre tags are split correctly.
- The song info sheet no longer overflows on small screens.
- Bookmark buttons that were still hardcoded English are localized.
- The themed launcher icon is restored.

### Security
- Credentials are redacted from debug network logs.

### Removed
- Android Auto media-library browsing and discovery. Standard MediaSession playback controls for notifications, lock screen, Bluetooth devices, and other system surfaces remain available.

## [0.2.0] - 2026-07-17

### Added
- Navidrome library selector for servers that expose more than one music library.
- The Artists tab and cloud albums are grouped by album artist.
- Source code and F-Droid links in the About screen, plus GitHub Sponsors metadata.

### Changed
- Material 3 Expressive pass: motion scheme, wavy progress indicators, and shape morphs.
- New app icon and redesigned header.
- Leaner R8 rules and regenerated baseline profiles.
- Coroutines, Flow, and Compose hygiene pass, plus dead-code and deprecated-API cleanup.
- Dependency bumps across Material 3, Compose, OkHttp, core-ktx, and lifecycle.

### Fixed
- Local server connections on Android 17.
- Plain HTTP is allowed for local Navidrome and Jellyfin servers, including Tailscale and VPN hosts.
- GitLab mirror repository guard after the organisation move.

### Security
- User-installed CAs are trusted so self-signed cloud servers work without disabling verification.
- State-changing media session commands are restricted to trusted clients, and artwork sharing stays private behind explicit URI grants.

## [0.1.0] - 2026-06-09

### Initial release
- First public FOSS release of PixelPlayerOSS, an OSS-focused Android music player.
- Includes local music playback, playlists, favorites, lyrics, listening stats, dynamic Material 3 theming, widgets, and backup/restore.
- Keeps self-hosted library support for Navidrome/Subsonic and Jellyfin, plus optional LRCLIB lyrics and Deezer artist artwork lookups.

### Removed for FOSS
- Removed non-FOSS and Google Play oriented integrations: Telegram, NetEase, QQ Music, Google Drive, Gemini, Cast, Wear OS, Play Store billing, Firebase, Crashlytics, and Google Play Services runtime dependencies.
- Removed public scrobbling integrations such as Last.fm and ListenBrainz; self-hosted Navidrome/Subsonic playback reporting remains scoped to the user's own server.
- Removed bundled translations and the in-app language selector for the first FOSS release; the initial source release ships with English resources only.
- Removed release paths that depended on local/private signing artifacts, dummy signing values, or app-store-only assumptions.

### Release readiness
- Added F-Droid metadata, Fastlane store metadata, dependency/license documentation, privacy notes, security notes, and contributor guidance.
- Release builds now stay unsigned when local signing keys are absent, and `pixelplayer.disableReleaseSigning=true` forces unsigned verification builds even on a maintainer machine.
- Documented third-party asset and dependency licenses, including native/binary Maven artifacts and JitPack source trails.

## [0.8.9] - 2026-12-25

### Saneamiento rápido de ajustes
- Eliminada categoría `SettingsCategory.AI` y ajustes de IA dispersos; toda la funcionalidad de traducción ahora está dentro de *Settings → Letras* usando APIs gratuitas (sin depender de Gemini).
- Ruta `about_app` ahora navega directamente a *About screen* en lugar de pasar por categoría intermedia `SettingsCategory.ABOUT`.
- Corregido subtítulo con `%1$s` en `SettingsRegistry` usando descripción fija sin placeholders.
- Alineado rango del desenfoque de letras: valor por defecto cambiado de `2.5f` a `1.5f`; rango del deslizador `0.1f..2.0f` consistente en toda la app.
- Unificado valor por defecto de `NavBarCornerRadiusScreen` de `28f` a `32f` para coincidir con `UserPreferencesRepository`.
- Alineados valores iniciales en `SettingsViewModel`: `albumArtQuality` = HIGH, `showQueueHistory` = `false`, `tapBackgroundClosesPlayer` = `true`.
- Excluida clave `m3u_sync_config_v1` del backup para evitar importar URI de dispositivo a otro.
- Moved all Equalizer keys to `EqualizerModuleHandler` (antes solo había `custom_presets_json` y `pinned_presets_json`).
- Completado `ProvideSettingsHighlight` e indexado ajustes de *Experimental* y *Equalizer* en el buscador.

### Nuevas funciones y correcciones de usabilidad
- **Acceso directo Letras → IA**: cuando no hay clave Gemini configurada, se muestra un enlace rápido a la configuración de IA dentro de la pantalla de Letras.
- **Enlazar Biblioteca → Letras**: añadido botón de acceso rápido a *Letras* en la barra de acciones de *Library screen*.
- **Letras inmersivas desde Letras**: añadido toggle *Inmersivas* en la pantalla de ajustes de Letras, visible también desde *Library*.
- **Perfiles de audio por dispositivo**: guardado automático del preset del ecualizador, nivel de graves y modo ReplayGain/Salida USB según el dispositivo conectado (auriculares Bluetooth, DAC USB, altavoz del teléfono). Nueva clase `DeviceAudioProfile` y claves `device_audio_profile_json`.
- **Confirmación/guardado automático al salir de NavBarCornerRadiusScreen**: si el usuario cambia el radio de esquina y sale por gesto del sistema, se pide confirmación o se guarda automadamente antes de abandonar.
- **Botón «Restablecer ajustes de esta sección»**: nuevas funciones `resetAppearanceSettings()`, `resetLyricsSettings()` y `resetPlaybackSettings()` en `SettingsViewModel` para devolver una categoría a sus valores por defecto sin borrar toda la app ni la biblioteca.

### Quitar funcionalidad no visible
- Eliminada sección *Audio Bookmarks* del menú principal (sigue disponible para backup/restore interno).
- Quitar marcadores de interfaz principal por falta de utilidad visible.

### Incompatibilidades y migración
- Valores de preferencias `*_v1` Migración automática de claves `album_art_palette_style_v1` → `v2`, `app_theme_mode` unificado, y demás claves legacy al actualizar a esta versión.

### Performance & Stability
- Ajustes de Compose BOM y Material 3 consistentes con AGP 9.3.1.
- Corrección de desajustes de flujo en `SettingsUiState` vs `UserPreferencesRepository`.

### App polish included in this FOSS release
- Added smart playlist persistence, duplicate-track scanning, playback speed control, clearer playback/sync failure messages, and retry actions on album/artist detail failures.
- Improved accessibility for toggle states and song row actions.
