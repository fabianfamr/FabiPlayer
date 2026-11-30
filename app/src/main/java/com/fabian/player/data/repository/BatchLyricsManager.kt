package com.fabian.player.data.repository

import android.content.Context
import com.fabian.player.R
import com.fabian.player.data.model.Lyrics
import com.fabian.player.data.model.Song
import com.fabian.player.data.network.lyrics.LyricsTranslatorService
import com.fabian.player.data.preferences.LyricsAiPreferencesRepository
import com.fabian.player.data.preferences.UserPreferencesRepository
import com.fabian.player.di.AppScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

data class BatchFetchLyricsProgress(
    val isRunning: Boolean = false,
    val current: Int = 0,
    val total: Int = 0,
    val foundCount: Int = 0,
    val notFoundCount: Int = 0,
    val currentSongTitle: String = ""
)

data class BatchTranslateLyricsProgress(
    val isRunning: Boolean = false,
    val current: Int = 0,
    val total: Int = 0,
    val translatedCount: Int = 0,
    val alreadyCachedCount: Int = 0,
    val failedCount: Int = 0,
    val currentSongTitle: String = ""
)

/**
 * Coordinates background batch operations for fetching missing lyrics across the library and
 * translating all available song lyrics into the configured target language with persistent storage.
 */
@Singleton
class BatchLyricsManager @Inject constructor(
    private val musicRepository: MusicRepository,
    private val lyricsRepository: LyricsRepository,
    private val lyricsTranslatorService: LyricsTranslatorService,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val lyricsAiPreferencesRepository: LyricsAiPreferencesRepository,
    @AppScope private val appScope: CoroutineScope,
    @ApplicationContext private val context: Context
) {
    private val _fetchProgress = MutableStateFlow(BatchFetchLyricsProgress())
    val fetchProgress: StateFlow<BatchFetchLyricsProgress> = _fetchProgress.asStateFlow()

    private val _translateProgress = MutableStateFlow(BatchTranslateLyricsProgress())
    val translateProgress: StateFlow<BatchTranslateLyricsProgress> = _translateProgress.asStateFlow()

    private val _events = MutableSharedFlow<String>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<String> = _events.asSharedFlow()

    private val _songLyricsUpdates = MutableSharedFlow<Pair<String, Lyrics>>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val songLyricsUpdates: SharedFlow<Pair<String, Lyrics>> = _songLyricsUpdates.asSharedFlow()

    private var fetchJob: Job? = null
    private var translateJob: Job? = null

    fun startFetchMissingLyrics(enableExternalLyricsIfNeeded: Boolean = false) {
        if (fetchJob?.isActive == true) return

        fetchJob = appScope.launch(Dispatchers.IO) {
            var foundCount = 0
            var notFoundCount = 0
            try {
                if (enableExternalLyricsIfNeeded) {
                    userPreferencesRepository.setExternalLyricsEnabled(true)
                }

                val externalEnabled = userPreferencesRepository.externalLyricsEnabledFlow.first()
                if (!externalEnabled) {
                    _events.emit(context.getString(R.string.lyrics_remote_disabled))
                    return@launch
                }

                _fetchProgress.value = BatchFetchLyricsProgress(isRunning = true)

                val allSongs = musicRepository.getAllSongsOnce()
                val sourcePref = userPreferencesRepository.lyricsSourcePreferenceFlow.first()
                val missingSongs = allSongs.filter { song ->
                    val stored = lyricsRepository.getStoredLyrics(song)
                    stored == null || stored.first.synced.isNullOrEmpty()
                }

                if (missingSongs.isEmpty()) {
                    _fetchProgress.value = BatchFetchLyricsProgress()
                    _events.emit(context.getString(R.string.lyrics_batch_fetch_none_missing))
                    return@launch
                }

                missingSongs.forEachIndexed { index, song ->
                    if (!isActive) return@forEachIndexed
                    _fetchProgress.value = BatchFetchLyricsProgress(
                        isRunning = true,
                        current = index + 1,
                        total = missingSongs.size,
                        foundCount = foundCount,
                        notFoundCount = notFoundCount,
                        currentSongTitle = song.title
                    )

                    val localFound = runCatching {
                        lyricsRepository.getLocalOrStoredLyrics(
                            song = song,
                            sourcePreference = sourcePref,
                            requireSynced = true
                        )
                    }.getOrNull()

                    if (localFound != null && !localFound.first.synced.isNullOrEmpty()) {
                        val (lyrics, raw) = localFound
                        song.id.toLongOrNull()?.let { numericId ->
                            runCatching { musicRepository.updateLyrics(numericId, raw) }
                                .onFailure { Timber.tag(TAG).w(it, "Failed to sync local lyrics for ${song.id}") }
                        }
                        foundCount++
                        _songLyricsUpdates.tryEmit(song.id to lyrics)
                    } else {
                        val remoteResult = runCatching {
                            musicRepository.getSyncedLyricsFromRemote(song)
                        }.getOrElse { Result.failure(it) }

                        val fetchedPair = remoteResult.getOrNull()
                        if (fetchedPair != null && !fetchedPair.first.synced.isNullOrEmpty()) {
                            val (lyrics, raw) = fetchedPair
                            song.id.toLongOrNull()?.let { numericId ->
                                runCatching { musicRepository.updateLyrics(numericId, raw) }
                                    .onFailure { Timber.tag(TAG).w(it, "Failed to sync remote lyrics for ${song.id}") }
                            }
                            foundCount++
                            _songLyricsUpdates.tryEmit(song.id to lyrics)
                        } else {
                            notFoundCount++
                        }

                        if (index < missingSongs.lastIndex) {
                            delay(REMOTE_FETCH_SPACING_MS)
                        }
                    }

                    _fetchProgress.value = BatchFetchLyricsProgress(
                        isRunning = true,
                        current = index + 1,
                        total = missingSongs.size,
                        foundCount = foundCount,
                        notFoundCount = notFoundCount,
                        currentSongTitle = song.title
                    )
                }

                _fetchProgress.value = BatchFetchLyricsProgress()
                _events.emit(
                    context.getString(
                        R.string.lyrics_batch_fetch_complete,
                        foundCount,
                        notFoundCount
                    )
                )
            } catch (e: CancellationException) {
                _fetchProgress.value = BatchFetchLyricsProgress()
                _events.tryEmit(context.getString(R.string.lyrics_batch_fetch_cancelled, foundCount))
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Batch missing lyrics fetch failed")
                _fetchProgress.value = BatchFetchLyricsProgress()
                _events.emit(context.getString(R.string.lyrics_batch_fetch_failed))
            }
        }
    }

    fun cancelFetchMissingLyrics() {
        fetchJob?.cancel()
        fetchJob = null
    }

    fun startTranslateAllLyrics() {
        if (translateJob?.isActive == true) return

        translateJob = appScope.launch(Dispatchers.IO) {
            var translatedCount = 0
            var alreadyCachedCount = 0
            var failedCount = 0
            try {
                _translateProgress.value = BatchTranslateLyricsProgress(isRunning = true)

                val allSongs = musicRepository.getAllSongsOnce()
                val sourcePref = userPreferencesRepository.lyricsSourcePreferenceFlow.first()
                val targetLang = lyricsAiPreferencesRepository.resolveTargetLanguageCode(
                    lyricsAiPreferencesRepository.getTargetLanguage()
                )
                val apiKey = lyricsAiPreferencesRepository.getGeminiApiKey()
                val geminiModel = lyricsAiPreferencesRepository.getGeminiModel()

                val songsWithBaseLyrics = ArrayList<Pair<Song, Lyrics>>(allSongs.size)
                for (song in allSongs) {
                    if (!isActive) break
                    val pair = runCatching {
                        lyricsRepository.getLocalOrStoredLyrics(song, sourcePref)
                    }.getOrNull() ?: continue
                    val base = LyricsTranslatorService.stripTranslations(pair.first)
                    if (LyricsTranslatorService.extractTranslatableLines(base).isNotEmpty()) {
                        songsWithBaseLyrics.add(song to base)
                    }
                }

                if (songsWithBaseLyrics.isEmpty()) {
                    _translateProgress.value = BatchTranslateLyricsProgress()
                    _events.emit(context.getString(R.string.lyrics_batch_translate_no_lyrics))
                    return@launch
                }

                var consecutiveFailures = 0
                songsWithBaseLyrics.forEachIndexed { index, (song, baseLyrics) ->
                    if (!isActive || consecutiveFailures >= MAX_CONSECUTIVE_TRANSLATE_FAILURES) return@forEachIndexed
                    _translateProgress.value = BatchTranslateLyricsProgress(
                        isRunning = true,
                        current = index + 1,
                        total = songsWithBaseLyrics.size,
                        translatedCount = translatedCount,
                        alreadyCachedCount = alreadyCachedCount,
                        failedCount = failedCount,
                        currentSongTitle = song.title
                    )

                    val cached = runCatching {
                        lyricsTranslatorService.findCachedTranslation(
                            songId = song.id,
                            targetLanguageCode = targetLang,
                            lyrics = baseLyrics,
                            geminiApiKey = apiKey,
                            geminiModel = geminiModel
                        )
                    }.getOrNull()

                    if (cached != null) {
                        alreadyCachedCount++
                        consecutiveFailures = 0
                        _songLyricsUpdates.tryEmit(song.id to cached)
                    } else {
                        val outcome = runCatching {
                            lyricsTranslatorService.translateLyrics(
                                songId = song.id,
                                title = song.title,
                                artist = song.displayArtist,
                                lyrics = baseLyrics,
                                targetLanguageCode = targetLang,
                                geminiApiKey = apiKey,
                                geminiModel = geminiModel
                            )
                        }.getOrElse { Result.failure(it) }

                        var didNetworkTranslate = false
                        outcome.onSuccess {
                            if (it.skippedSameLanguage || it.fromCache) {
                                alreadyCachedCount++
                            } else {
                                translatedCount++
                                didNetworkTranslate = true
                            }
                            consecutiveFailures = 0
                            _songLyricsUpdates.tryEmit(song.id to it.lyrics)
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            failedCount++
                            consecutiveFailures++
                            Timber.tag(TAG).w(error, "Batch translation failed for ${song.title}")
                        }

                        if (didNetworkTranslate && index < songsWithBaseLyrics.lastIndex && consecutiveFailures < MAX_CONSECUTIVE_TRANSLATE_FAILURES) {
                            delay(TRANSLATE_SPACING_MS)
                        }
                    }

                    _translateProgress.value = BatchTranslateLyricsProgress(
                        isRunning = true,
                        current = index + 1,
                        total = songsWithBaseLyrics.size,
                        translatedCount = translatedCount,
                        alreadyCachedCount = alreadyCachedCount,
                        failedCount = failedCount,
                        currentSongTitle = song.title
                    )
                }

                _translateProgress.value = BatchTranslateLyricsProgress()
                _events.emit(
                    context.getString(
                        R.string.lyrics_batch_translate_complete,
                        translatedCount,
                        alreadyCachedCount,
                        failedCount
                    )
                )
            } catch (e: CancellationException) {
                _translateProgress.value = BatchTranslateLyricsProgress()
                _events.tryEmit(
                    context.getString(R.string.lyrics_batch_translate_cancelled, translatedCount)
                )
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Batch translate lyrics failed")
                _translateProgress.value = BatchTranslateLyricsProgress()
                _events.emit(context.getString(R.string.lyrics_ai_translate_failed))
            }
        }
    }

    fun cancelTranslateAllLyrics() {
        translateJob?.cancel()
        translateJob = null
    }

    companion object {
        private const val TAG = "BatchLyricsManager"
        private const val REMOTE_FETCH_SPACING_MS = 350L
        private const val TRANSLATE_SPACING_MS = 650L
        private const val MAX_CONSECUTIVE_TRANSLATE_FAILURES = 3
    }
}
