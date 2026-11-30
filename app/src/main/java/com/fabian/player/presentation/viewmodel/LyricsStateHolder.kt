package com.fabian.player.presentation.viewmodel

import android.content.Context
import com.fabian.player.R
import com.fabian.player.data.media.AudioMetadataReader
import com.fabian.player.data.media.CoverArtUpdate
import com.fabian.player.data.media.SongMetadataEditor
import com.fabian.player.data.model.Lyrics
import com.fabian.player.data.model.LyricsSourcePreference
import com.fabian.player.data.model.Song
import com.fabian.player.data.network.lyrics.LyricsTranslatorService
import com.fabian.player.data.preferences.LyricsAiPreferencesRepository
import com.fabian.player.data.preferences.UserPreferencesRepository
import com.fabian.player.data.repository.BatchLyricsManager
import com.fabian.player.data.repository.LyricsSearchResult
import com.fabian.player.data.repository.MusicRepository
import com.fabian.player.data.repository.NoLyricsFoundException
import com.fabian.player.utils.LyricsImportSecurity
import com.fabian.player.utils.LyricsImportValidationResult
import com.fabian.player.utils.LyricsUtils
import com.fabian.player.utils.ValidatedLyricsImport
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.collections.immutable.toImmutableList
import java.util.concurrent.ConcurrentHashMap

/**
 * Callback interface for lyrics loading results.
 * Used to update StablePlayerState in PlayerViewModel.
 */
interface LyricsLoadCallback {
    fun onLoadingStarted(songId: String)
    fun onLyricsLoaded(songId: String, lyrics: Lyrics?)
    fun onTranslatingChanged(songId: String, isTranslating: Boolean) {}
}

/**
 * Manages lyrics loading, search state, and sync offset.
 * Extracted from PlayerViewModel to improve modularity.
 */
@Singleton
class LyricsStateHolder @Inject constructor(
    private val musicRepository: MusicRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val songMetadataEditor: SongMetadataEditor,
    private val lyricsTranslatorService: LyricsTranslatorService?,
    private val lyricsAiPreferencesRepository: LyricsAiPreferencesRepository?,
    @ApplicationContext private val context: Context?,
    private val batchLyricsManager: BatchLyricsManager?
) {
    constructor(
        musicRepository: MusicRepository,
        userPreferencesRepository: UserPreferencesRepository,
        songMetadataEditor: SongMetadataEditor
    ) : this(musicRepository, userPreferencesRepository, songMetadataEditor, null, null, null, null)

    private var scope: CoroutineScope? = null
    private var loadingJob: Job? = null
    private var translationJob: Job? = null
    /** The scope [loadingJob] runs in. */
    private var loadingScope: CoroutineScope? = null
    /** The automatic load [loadingJob] is running, so a handover can restart it. */
    private var pendingLoad: Pair<Song, LyricsSourcePreference>? = null
    private var loadCallback: LyricsLoadCallback? = null
    private val owners = OwnerStack<Pair<CoroutineScope, LyricsLoadCallback>> { it.first }

    private val _currentSongSyncOffset = MutableStateFlow(0)
    val currentSongSyncOffset: StateFlow<Int> = _currentSongSyncOffset.asStateFlow()

    private val _searchUiState = MutableStateFlow<LyricsSearchUiState>(LyricsSearchUiState.Idle)
    val searchUiState: StateFlow<LyricsSearchUiState> = _searchUiState.asStateFlow()

    private val _songUpdates = kotlinx.coroutines.flow.MutableSharedFlow<Pair<Song, Lyrics?>>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    val songUpdates = _songUpdates.asSharedFlow()

    private val _messageEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    val messageEvents = _messageEvents.asSharedFlow()

    private val baseLyricsBySongId = ConcurrentHashMap<String, Lyrics>()

    /**
     * Initialize with coroutine scope and callback from ViewModel.
     */
    fun initialize(
        coroutineScope: CoroutineScope,
        callback: LyricsLoadCallback,
        stablePlayerState: StateFlow<com.fabian.player.presentation.viewmodel.StablePlayerState>
    ) {
        owners.push(coroutineScope to callback)
        scope = coroutineScope
        loadCallback = callback

        coroutineScope.launch {
            stablePlayerState
                .map { it.currentSong?.id }
                .distinctUntilChanged()
                .collect { songId ->
                    if (songId != null) {
                        updateSyncOffsetForSong(songId)
                    }
                }
        }

        val aiPrefs = lyricsAiPreferencesRepository
        if (aiPrefs != null) {
            coroutineScope.launch {
                combine(
                    aiPrefs.autoTranslateLyricsFlow,
                    aiPrefs.targetLanguageFlow
                ) { autoTranslate, targetLang -> autoTranslate to targetLang }
                    .distinctUntilChanged()
                    .drop(1)
                    .collect { (autoTranslate, targetLang) ->
                        val current = stablePlayerState.value
                        val currentSong = current.currentSong ?: return@collect
                        val currentLyrics = current.lyrics ?: return@collect
                        val base = baseLyricsBySongId[currentSong.id]
                            ?: LyricsTranslatorService.stripTranslations(currentLyrics)
                        if (hasValidLyrics(base)) {
                            baseLyricsBySongId[currentSong.id] = base
                            if (autoTranslate) {
                                val resolvedLang = aiPrefs.resolveTargetLanguageCode(targetLang)
                                if (LyricsTranslatorService.areAllLinesInTargetLanguage(base, resolvedLang)) {
                                    loadCallback?.onLyricsLoaded(currentSong.id, base)
                                } else {
                                    launchTranslation(currentSong, base, showFeedback = false, forceRefresh = false)
                                }
                            }
                        }
                    }
            }
        }

        val batchManager = batchLyricsManager
        if (batchManager != null) {
            coroutineScope.launch {
                batchManager.songLyricsUpdates.collect { (updatedSongId, updatedLyrics) ->
                    val activeSong = stablePlayerState.value.currentSong ?: return@collect
                    if (activeSong.id == updatedSongId && hasValidLyrics(updatedLyrics)) {
                        baseLyricsBySongId[updatedSongId] =
                            LyricsTranslatorService.stripTranslations(updatedLyrics)
                        loadCallback?.onLyricsLoaded(updatedSongId, updatedLyrics)
                    }
                }
            }
        }
    }

    /**
     * Load lyrics for a song.
     * @param song The song to load lyrics for
     * @param sourcePreference The preferred source for lyrics
     */
    fun loadLyricsForSong(song: Song, sourcePreference: LyricsSourcePreference) {
        loadingJob?.cancel()
        translationJob?.cancel()
        val targetSongId = song.id
        val request = song to sourcePreference
        pendingLoad = request
        loadingScope = scope

        loadingJob = scope?.launch {
            loadCallback?.onLoadingStarted(targetSongId)

            val fetchedLyrics = try {
                withContext(Dispatchers.IO) {
                    musicRepository.getLyrics(
                        song = song,
                        sourcePreference = sourcePreference
                    )
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                null
            }

            if (pendingLoad === request) pendingLoad = null

            if (fetchedLyrics != null && hasValidLyrics(fetchedLyrics)) {
                val base = LyricsTranslatorService.stripTranslations(fetchedLyrics)
                baseLyricsBySongId[targetSongId] = base

                val translator = lyricsTranslatorService
                val aiPrefs = lyricsAiPreferencesRepository
                val autoTranslate = aiPrefs?.getAutoTranslateLyrics() == true

                var deliveredLyrics = fetchedLyrics
                var resolvedLang: String? = null
                if (translator != null && aiPrefs != null) {
                    val storedLang = aiPrefs.getTargetLanguage()
                    resolvedLang = aiPrefs.resolveTargetLanguageCode(storedLang)
                    val apiKey = aiPrefs.getGeminiApiKey()
                    val geminiModel = aiPrefs.getGeminiModel()
                    val cached = translator.findCachedTranslation(
                        songId = targetSongId,
                        targetLanguageCode = resolvedLang,
                        lyrics = base,
                        geminiApiKey = apiKey,
                        geminiModel = geminiModel
                    )
                    if (cached != null) {
                        deliveredLyrics = cached
                    }
                }

                loadCallback?.onLyricsLoaded(targetSongId, deliveredLyrics)

                if (deliveredLyrics === fetchedLyrics && autoTranslate &&
                    (resolvedLang == null || !LyricsTranslatorService.areAllLinesInTargetLanguage(base, resolvedLang))
                ) {
                    launchTranslation(song = song, lyrics = base, showFeedback = false, forceRefresh = false)
                }
            } else {
                loadCallback?.onLyricsLoaded(targetSongId, fetchedLyrics)
            }
        }
    }

    /**
     * Applies persisted lyrics from repository and restores any cached translation.
     */
    fun applyPersistedLyrics(song: Song, persistedLyrics: Lyrics) {
        if (!hasValidLyrics(persistedLyrics)) return
        val targetSongId = song.id
        val base = LyricsTranslatorService.stripTranslations(persistedLyrics)
        baseLyricsBySongId[targetSongId] = base

        val translator = lyricsTranslatorService
        val aiPrefs = lyricsAiPreferencesRepository
        if (translator == null || aiPrefs == null) {
            loadCallback?.onLyricsLoaded(targetSongId, persistedLyrics)
            return
        }

        scope?.launch {
            val storedLang = aiPrefs.getTargetLanguage()
            val resolvedLang = aiPrefs.resolveTargetLanguageCode(storedLang)
            val apiKey = aiPrefs.getGeminiApiKey()
            val geminiModel = aiPrefs.getGeminiModel()
            val cached = translator.findCachedTranslation(
                songId = targetSongId,
                targetLanguageCode = resolvedLang,
                lyrics = base,
                geminiApiKey = apiKey,
                geminiModel = geminiModel
            )
            if (cached != null) {
                loadCallback?.onLyricsLoaded(targetSongId, cached)
            } else {
                loadCallback?.onLyricsLoaded(targetSongId, persistedLyrics)
                if (aiPrefs.getAutoTranslateLyrics() &&
                    !LyricsTranslatorService.areAllLinesInTargetLanguage(base, resolvedLang)
                ) {
                    launchTranslation(song = song, lyrics = base, showFeedback = false, forceRefresh = false)
                }
            }
        }
    }

    /**
     * Cancel any ongoing lyrics loading.
     */
    fun cancelLoading() {
        loadingJob?.cancel()
        translationJob?.cancel()
        pendingLoad = null
    }

    /**
     * Translates [currentLyrics] and generates phonetic pronunciation using Gemini (when an API
     * key is configured) or the free automatic translator fallback.
     */
    fun translateLyricsForSong(song: Song, currentLyrics: Lyrics, forceRefresh: Boolean = true) {
        if (!hasValidLyrics(currentLyrics)) return
        val base = baseLyricsBySongId[song.id] ?: LyricsTranslatorService.stripTranslations(currentLyrics)
        baseLyricsBySongId[song.id] = base
        launchTranslation(song = song, lyrics = base, showFeedback = true, forceRefresh = forceRefresh)
    }

    private fun launchTranslation(
        song: Song,
        lyrics: Lyrics,
        showFeedback: Boolean,
        forceRefresh: Boolean
    ) {
        val translator = lyricsTranslatorService ?: return
        val aiPrefs = lyricsAiPreferencesRepository ?: return
        val targetSongId = song.id
        val baseLyrics = baseLyricsBySongId[targetSongId] ?: LyricsTranslatorService.stripTranslations(lyrics)
        baseLyricsBySongId[targetSongId] = baseLyrics

        translationJob?.cancel()
        translationJob = scope?.launch {
            loadCallback?.onTranslatingChanged(targetSongId, true)
            try {
                val storedLang = aiPrefs.getTargetLanguage()
                val resolvedLang = aiPrefs.resolveTargetLanguageCode(storedLang)
                val apiKey = aiPrefs.getGeminiApiKey()
                val geminiModel = aiPrefs.getGeminiModel()

                translator.translateLyrics(
                    songId = targetSongId,
                    title = song.title,
                    artist = song.displayArtist,
                    lyrics = baseLyrics,
                    targetLanguageCode = resolvedLang,
                    geminiApiKey = apiKey,
                    geminiModel = geminiModel,
                    forceRefresh = forceRefresh
                ).onSuccess { outcome ->
                    loadCallback?.onLyricsLoaded(targetSongId, outcome.lyrics)
                    if (showFeedback) {
                        val ctx = context
                        if (ctx != null) {
                            val message = when {
                                outcome.skippedSameLanguage ->
                                    ctx.getString(R.string.lyrics_ai_already_in_target_language)
                                outcome.fallbackReason != null ->
                                    ctx.getString(R.string.lyrics_ai_translate_fallback, outcome.fallbackReason)
                                outcome.usedGemini && !outcome.fromCache ->
                                    ctx.getString(R.string.lyrics_ai_translate_success_gemini)
                                !outcome.fromCache ->
                                    ctx.getString(R.string.lyrics_ai_translate_success_free)
                                else -> null
                            }
                            if (message != null) _messageEvents.emit(message)
                        }
                    }
                }.onFailure {
                    if (showFeedback) {
                        context?.let { ctx ->
                            _messageEvents.emit(ctx.getString(R.string.lyrics_ai_translate_failed))
                        }
                    }
                }
            } finally {
                loadCallback?.onTranslatingChanged(targetSongId, false)
            }
        }
    }

    /**
     * Set sync offset for a song.
     */
    fun setSyncOffset(songId: String, offsetMs: Int) {
        scope?.launch {
            userPreferencesRepository.setLyricsSyncOffset(songId, offsetMs)
            _currentSongSyncOffset.value = offsetMs
        }
    }

    /**
     * Update sync offset from song ID (called when song changes).
     */
    suspend fun updateSyncOffsetForSong(songId: String) {
        val offset = userPreferencesRepository.getLyricsSyncOffset(songId)
        _currentSongSyncOffset.value = offset
    }

    /**
     * Reset the lyrics search state to idle.
     */
    fun resetSearchState() {
        _searchUiState.value = LyricsSearchUiState.Idle
    }

    /**
     * Fetch lyrics for the given song, respecting the user's source preference.
     */
    fun fetchLyricsForSong(
        song: Song,
        forcePickResults: Boolean,
        sourcePreference: LyricsSourcePreference,
        contextHelper: (Int) -> String
    ) {
        loadingJob?.cancel()
        pendingLoad = null
        loadingScope = scope
        loadingJob = scope?.launch {
            _searchUiState.value = LyricsSearchUiState.Loading

            if (!forcePickResults) {
                val storedLyrics = withContext(Dispatchers.IO) {
                    musicRepository.getStoredLyrics(song)
                }
                if (storedLyrics != null) {
                    val (lyrics, rawLyrics) = storedLyrics
                    _searchUiState.value = LyricsSearchUiState.Success(lyrics)
                    _songUpdates.emit(song.withPersistedLyrics(rawLyrics, refreshedAlbumArtUri = null) to lyrics)
                    _messageEvents.emit(contextHelper(R.string.lyrics_already_available))
                    return@launch
                }
            }

            val localSourceChecks: List<suspend () -> Pair<String, Int>?> = when (sourcePreference) {
                LyricsSourcePreference.API_FIRST -> emptyList()
                LyricsSourcePreference.EMBEDDED_FIRST -> listOf(
                    { readEmbeddedLyricsFromFile(song)?.let { it to R.string.lyrics_embedded_already_available } },
                    { readLocalLyricsFile(song)?.let { it to R.string.local_lrc_already_available } }
                )
                LyricsSourcePreference.LOCAL_FIRST -> listOf(
                    { readLocalLyricsFile(song)?.let { it to R.string.local_lrc_already_available } },
                    { readEmbeddedLyricsFromFile(song)?.let { it to R.string.lyrics_embedded_already_available } }
                )
            }

            for (sourceCheck in localSourceChecks) {
                val result = withContext(Dispatchers.IO) { sourceCheck() }
                if (result != null) {
                    val (rawLyrics, messageResId) = result
                    val parsed = LyricsUtils.parseLyrics(rawLyrics)
                    if (hasValidLyrics(parsed)) {
                        val lyrics = parsed.copy(areFromRemote = false)
                        _searchUiState.value = LyricsSearchUiState.Success(lyrics)

                        val songId = song.id.toLongOrNull()
                        if (songId != null) {
                            musicRepository.updateLyrics(songId, rawLyrics)
                        }

                        _songUpdates.emit(song.copy(lyrics = rawLyrics) to lyrics)
                        _messageEvents.emit(contextHelper(messageResId))
                        return@launch
                    }
                }
            }

            if (forcePickResults) {
                musicRepository.searchRemoteLyrics(song)
                    .onSuccess { (query, results) ->
                        _searchUiState.value = LyricsSearchUiState.PickResult(query, results.toImmutableList())
                    }
                    .onFailure { error ->
                        handleError(error)
                    }
            } else {
                musicRepository.getLyricsFromRemote(song)
                    .onSuccess { (lyrics, rawLyrics) ->
                        _searchUiState.value = LyricsSearchUiState.Success(lyrics)
                        val refreshedAlbumArtUri = persistLyricsToFileMetadataIfPossible(song, rawLyrics)
                        val updatedSong = song.withPersistedLyrics(rawLyrics, refreshedAlbumArtUri)
                        _songUpdates.emit(updatedSong to lyrics)
                    }
                    .onFailure { error ->
                        if (error is NoLyricsFoundException) {
                            musicRepository.searchRemoteLyrics(song)
                                .onSuccess { (query, results) ->
                                    _searchUiState.value = LyricsSearchUiState.PickResult(query, results.toImmutableList())
                                }
                                .onFailure { searchError -> handleError(searchError) }
                        } else {
                            handleError(error)
                        }
                    }
            }
        }
    }

    /**
     * Manual search by query.
     */
    fun searchLyricsManually(title: String, artist: String?) {
        if (title.isBlank()) return
        loadingJob?.cancel()
        pendingLoad = null
        loadingScope = scope
        loadingJob = scope?.launch {
            _searchUiState.value = LyricsSearchUiState.Loading
            musicRepository.searchRemoteLyricsByQuery(title, artist)
                .onSuccess { (q, results) ->
                    _searchUiState.value = LyricsSearchUiState.PickResult(q, results.toImmutableList())
                }
                .onFailure { error -> handleError(error) }
        }
    }

    /**
     * Accept a search result.
     */
    fun acceptLyricsSearchResult(result: LyricsSearchResult, currentSong: Song) {
        scope?.launch {
            _searchUiState.value = LyricsSearchUiState.Success(result.lyrics)

            currentSong.id.toLongOrNull()?.let { songId ->
                musicRepository.updateLyrics(songId, result.rawLyrics)
            }

            val refreshedAlbumArtUri = persistLyricsToFileMetadataIfPossible(currentSong, result.rawLyrics)
            val updatedSong = currentSong.withPersistedLyrics(result.rawLyrics, refreshedAlbumArtUri)

            _songUpdates.emit(updatedSong to result.lyrics)
            maybeAutoTranslate(updatedSong, result.lyrics)
        }
    }

    /**
     * Import from file.
     */
    fun importLyricsFromFile(songId: Long, validatedImport: ValidatedLyricsImport, currentSong: Song?) {
        scope?.launch {
            val sanitizedContent = validatedImport.sanitizedContent
            val parsedLyrics = validatedImport.parsedLyrics

            musicRepository.updateLyrics(songId, sanitizedContent)

            if (currentSong != null && currentSong.id.toLongOrNull() == songId) {
                val refreshedAlbumArtUri = persistLyricsToFileMetadataIfPossible(currentSong, sanitizedContent)
                val updatedSong = currentSong.withPersistedLyrics(sanitizedContent, refreshedAlbumArtUri)
                val validLyrics = parsedLyrics.takeIf(::hasValidLyrics)
                _songUpdates.emit(updatedSong to validLyrics)
                if (validLyrics != null) {
                    maybeAutoTranslate(updatedSong, validLyrics)
                }
            }

            _messageEvents.emit(context?.getString(R.string.lyrics_imported_success) ?: "Lyrics imported successfully!")
        }
    }

    private suspend fun maybeAutoTranslate(song: Song, lyrics: Lyrics) {
        val aiPrefs = lyricsAiPreferencesRepository ?: return
        if (hasValidLyrics(lyrics) && aiPrefs.getAutoTranslateLyrics()) {
            launchTranslation(song = song, lyrics = lyrics, showFeedback = false, forceRefresh = false)
        }
    }

    fun resetLyrics(songId: Long) {
        cancelLoading()
        resetSearchState()
        baseLyricsBySongId.remove(songId.toString())
        lyricsTranslatorService?.clearCacheForSong(songId.toString())
        scope?.launch {
            musicRepository.resetLyrics(songId)
            _songUpdates.emit(Song.emptySong().copy(id = songId.toString()) to null)
        }
    }

    fun resetAllLyrics() {
        cancelLoading()
        resetSearchState()
        baseLyricsBySongId.clear()
        lyricsTranslatorService?.clearAllCache()
        scope?.launch {
            musicRepository.resetAllLyrics()
        }
    }

    private fun handleError(error: Throwable) {
        _searchUiState.value = if (error is NoLyricsFoundException) {
            LyricsSearchUiState.NotFound(context?.getString(R.string.lyrics_not_found) ?: "Lyrics not found")
        } else {
            LyricsSearchUiState.Error(error.message ?: context?.getString(R.string.error_unknown) ?: "Unknown error")
        }
    }

    private fun hasValidLyrics(lyrics: Lyrics?): Boolean {
        if (lyrics == null) return false
        return !lyrics.synced.isNullOrEmpty() || !lyrics.plain.isNullOrEmpty()
    }

    private fun readEmbeddedLyricsFromFile(song: Song): String? {
        song.lyrics
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        return runCatching {
            AudioMetadataReader.read(File(song.path))
                ?.lyrics
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun readLocalLyricsFile(song: Song): String? {
        return runCatching {
            val songFile = File(song.path)
            val directory = songFile.parentFile ?: return@runCatching null
            for (extension in LyricsImportSecurity.supportedFileExtensions()) {
                val lyricsFile = File(directory, "${songFile.nameWithoutExtension}.$extension")
                if (!lyricsFile.exists() || !lyricsFile.canRead()) continue

                when (val validation = LyricsImportSecurity.validateLocalLyricsFile(lyricsFile)) {
                    is LyricsImportValidationResult.Valid -> return@runCatching validation.value.sanitizedContent
                    is LyricsImportValidationResult.Invalid -> continue
                }
            }
            null
        }.getOrNull()
    }

    private suspend fun persistLyricsToFileMetadataIfPossible(song: Song, rawLyrics: String): String? {
        val songId = song.id.toLongOrNull() ?: return null
        val normalizedLyrics = rawLyrics.trim()
        if (normalizedLyrics.isBlank()) return null

        return withContext(Dispatchers.IO) {
            val existingArtwork = runCatching {
                AudioMetadataReader.read(File(song.path))?.artwork
            }.getOrNull()

            val coverArtUpdate = existingArtwork?.let { artwork ->
                CoverArtUpdate(
                    bytes = artwork.bytes,
                    mimeType = artwork.mimeType ?: "image/jpeg"
                )
            }

            runCatching {
                songMetadataEditor.editSongMetadata(
                    songId = songId,
                    newTitle = song.title,
                    newArtist = song.artist,
                    newAlbum = song.album,
                    newGenre = song.genre ?: "",
                    newLyrics = normalizedLyrics,
                    newTrackNumber = song.trackNumber,
                    newDiscNumber = song.discNumber,
                    coverArtUpdate = coverArtUpdate
                )
            }.getOrNull()?.updatedAlbumArtUri
        }
    }

    /**
     * A stale PlayerViewModel clearing leaves the newer binding alone; the current one clearing
     * hands lyric loading back to the previous live PlayerViewModel. Its sync-offset collector
     * from [initialize] is still running in its own scope.
     */
    fun onCleared(owner: CoroutineScope) {
        owners.remove(owner) { next ->
            if (next == null) {
                loadingJob?.cancel()
                translationJob?.cancel()
            }
            scope = next?.first
            loadCallback = next?.second
        }
        // A load dies with the scope it was launched in. An interrupted automatic load would
        // leave the song's lyrics loading, and the survivor doesn't reload an unchanged song,
        // so restart it in the scope that is current now.
        if (loadingScope === owner) {
            val interrupted = pendingLoad
            loadingJob = null
            loadingScope = null
            pendingLoad = null
            if (interrupted != null && scope != null) {
                loadLyricsForSong(interrupted.first, interrupted.second)
            }
        }
    }
}

internal fun Song.withPersistedLyrics(rawLyrics: String, refreshedAlbumArtUri: String?): Song {
    return copy(
        lyrics = rawLyrics,
        albumArtUriString = refreshedAlbumArtUri ?: albumArtUriString
    )
}
