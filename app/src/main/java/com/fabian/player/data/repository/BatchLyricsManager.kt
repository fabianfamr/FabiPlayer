package com.fabian.player.data.repository

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.fabian.player.R
import com.fabian.player.data.model.Lyrics
import com.fabian.player.data.model.Song
import com.fabian.player.data.network.lyrics.LyricsTranslatorService
import com.fabian.player.data.preferences.LyricsAiPreferencesRepository
import com.fabian.player.data.preferences.UserPreferencesRepository
import com.fabian.player.data.worker.BatchFetchLyricsWorker
import com.fabian.player.data.worker.BatchTranslateLyricsWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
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
 * Coordinates persistent background WorkManager tasks for fetching missing lyrics across the
 * library and translating all available song lyrics into the configured target language.
 */
@Singleton
class BatchLyricsManager @Inject constructor(
    private val musicRepository: MusicRepository,
    private val lyricsRepository: LyricsRepository,
    private val lyricsTranslatorService: LyricsTranslatorService,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val lyricsAiPreferencesRepository: LyricsAiPreferencesRepository,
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

    @Volatile
    private var lastFetchFoundCount: Int = 0

    @Volatile
    private var lastTranslateCount: Int = 0

    fun startFetchMissingLyrics(enableExternalLyricsIfNeeded: Boolean = false) {
        if (_fetchProgress.value.isRunning) return
        _fetchProgress.value = BatchFetchLyricsProgress(isRunning = true)
        val request = OneTimeWorkRequestBuilder<BatchFetchLyricsWorker>()
            .setInputData(
                workDataOf(
                    BatchFetchLyricsWorker.KEY_ENABLE_EXTERNAL_LYRICS to enableExternalLyricsIfNeeded
                )
            )
            .addTag(WORK_FETCH_MISSING_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_FETCH_MISSING_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    fun cancelFetchMissingLyrics() {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_FETCH_MISSING_NAME)
        _fetchProgress.value = BatchFetchLyricsProgress()
    }

    fun startTranslateAllLyrics() {
        if (_translateProgress.value.isRunning) return
        _translateProgress.value = BatchTranslateLyricsProgress(isRunning = true)
        val request = OneTimeWorkRequestBuilder<BatchTranslateLyricsWorker>()
            .addTag(WORK_TRANSLATE_ALL_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_TRANSLATE_ALL_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    fun cancelTranslateAllLyrics() {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_TRANSLATE_ALL_NAME)
        _translateProgress.value = BatchTranslateLyricsProgress()
    }

    suspend fun executeFetchMissingLyrics(
        enableExternalLyricsIfNeeded: Boolean = false,
        onProgress: suspend (BatchFetchLyricsProgress) -> Unit = {}
    ): String? = withContext(Dispatchers.IO) {
        var foundCount = 0
        var notFoundCount = 0
        lastFetchFoundCount = 0
        try {
            if (enableExternalLyricsIfNeeded) {
                userPreferencesRepository.setExternalLyricsEnabled(true)
            }

            val externalEnabled = userPreferencesRepository.externalLyricsEnabledFlow.first()
            if (!externalEnabled) {
                val msg = context.getString(R.string.lyrics_remote_disabled)
                _fetchProgress.value = BatchFetchLyricsProgress()
                _events.emit(msg)
                return@withContext msg
            }

            val initial = BatchFetchLyricsProgress(isRunning = true)
            _fetchProgress.value = initial
            onProgress(initial)

            val allSongs = musicRepository.getAllSongsOnce()
            val sourcePref = userPreferencesRepository.lyricsSourcePreferenceFlow.first()
            val missingSongs = allSongs.filter { song ->
                currentCoroutineContext().ensureActive()
                val stored = lyricsRepository.getStoredLyrics(song)
                stored == null || stored.first.synced.isNullOrEmpty()
            }

            if (missingSongs.isEmpty()) {
                val msg = context.getString(R.string.lyrics_batch_fetch_none_missing)
                _fetchProgress.value = BatchFetchLyricsProgress()
                _events.emit(msg)
                return@withContext msg
            }

            missingSongs.forEachIndexed { index, song ->
                if (!currentCoroutineContext().isActive) throw CancellationException()
                val startingProgress = BatchFetchLyricsProgress(
                    isRunning = true,
                    current = index + 1,
                    total = missingSongs.size,
                    foundCount = foundCount,
                    notFoundCount = notFoundCount,
                    currentSongTitle = song.title
                )
                _fetchProgress.value = startingProgress
                onProgress(startingProgress)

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
                    lastFetchFoundCount = foundCount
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
                        lastFetchFoundCount = foundCount
                        _songLyricsUpdates.tryEmit(song.id to lyrics)
                    } else {
                        notFoundCount++
                    }

                    if (index < missingSongs.lastIndex) {
                        delay(REMOTE_FETCH_SPACING_MS)
                    }
                }

                val updatedProgress = BatchFetchLyricsProgress(
                    isRunning = true,
                    current = index + 1,
                    total = missingSongs.size,
                    foundCount = foundCount,
                    notFoundCount = notFoundCount,
                    currentSongTitle = song.title
                )
                _fetchProgress.value = updatedProgress
                onProgress(updatedProgress)
            }

            _fetchProgress.value = BatchFetchLyricsProgress()
            val summary = context.getString(
                R.string.lyrics_batch_fetch_complete,
                foundCount,
                notFoundCount
            )
            _events.emit(summary)
            summary
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Batch missing lyrics fetch failed")
            _fetchProgress.value = BatchFetchLyricsProgress()
            val msg = context.getString(R.string.lyrics_batch_fetch_failed)
            _events.emit(msg)
            msg
        }
    }

    fun onFetchCancelledExternally() {
        _fetchProgress.value = BatchFetchLyricsProgress()
        _events.tryEmit(context.getString(R.string.lyrics_batch_fetch_cancelled, lastFetchFoundCount))
    }

    suspend fun executeTranslateAllLyrics(
        onProgress: suspend (BatchTranslateLyricsProgress) -> Unit = {}
    ): String? = withContext(Dispatchers.IO) {
        var translatedCount = 0
        var alreadyCachedCount = 0
        var failedCount = 0
        lastTranslateCount = 0
        try {
            val initial = BatchTranslateLyricsProgress(isRunning = true)
            _translateProgress.value = initial
            onProgress(initial)

            val allSongs = musicRepository.getAllSongsOnce()
            val sourcePref = userPreferencesRepository.lyricsSourcePreferenceFlow.first()
            val targetLang = lyricsAiPreferencesRepository.resolveTargetLanguageCode(
                lyricsAiPreferencesRepository.getTargetLanguage()
            )
            val apiKey = lyricsAiPreferencesRepository.getGeminiApiKey()
            val geminiModel = lyricsAiPreferencesRepository.getGeminiModel()

            val songsWithBaseLyrics = ArrayList<Pair<Song, Lyrics>>(allSongs.size)
            for (song in allSongs) {
                currentCoroutineContext().ensureActive()
                val pair = runCatching {
                    lyricsRepository.getLocalOrStoredLyrics(song, sourcePref)
                }.getOrNull() ?: continue
                val base = LyricsTranslatorService.stripTranslations(pair.first)
                if (LyricsTranslatorService.extractTranslatableLines(base).isNotEmpty()) {
                    songsWithBaseLyrics.add(song to base)
                }
            }

            if (songsWithBaseLyrics.isEmpty()) {
                val msg = context.getString(R.string.lyrics_batch_translate_no_lyrics)
                _translateProgress.value = BatchTranslateLyricsProgress()
                _events.emit(msg)
                return@withContext msg
            }

            var consecutiveFailures = 0
            for ((index, entry) in songsWithBaseLyrics.withIndex()) {
                val (song, baseLyrics) = entry
                if (!currentCoroutineContext().isActive) throw CancellationException()
                if (consecutiveFailures >= MAX_CONSECUTIVE_TRANSLATE_FAILURES) break

                val startingProgress = BatchTranslateLyricsProgress(
                    isRunning = true,
                    current = index + 1,
                    total = songsWithBaseLyrics.size,
                    translatedCount = translatedCount,
                    alreadyCachedCount = alreadyCachedCount,
                    failedCount = failedCount,
                    currentSongTitle = song.title
                )
                _translateProgress.value = startingProgress
                onProgress(startingProgress)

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
                            lastTranslateCount = translatedCount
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

                val updatedProgress = BatchTranslateLyricsProgress(
                    isRunning = true,
                    current = index + 1,
                    total = songsWithBaseLyrics.size,
                    translatedCount = translatedCount,
                    alreadyCachedCount = alreadyCachedCount,
                    failedCount = failedCount,
                    currentSongTitle = song.title
                )
                _translateProgress.value = updatedProgress
                onProgress(updatedProgress)
            }

            _translateProgress.value = BatchTranslateLyricsProgress()
            val summary = context.getString(
                R.string.lyrics_batch_translate_complete,
                translatedCount,
                alreadyCachedCount,
                failedCount
            )
            _events.emit(summary)
            summary
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Batch translate lyrics failed")
            _translateProgress.value = BatchTranslateLyricsProgress()
            val msg = context.getString(R.string.lyrics_translate_failed)
            _events.emit(msg)
            msg
        }
    }

    fun onTranslateCancelledExternally() {
        _translateProgress.value = BatchTranslateLyricsProgress()
        _events.tryEmit(context.getString(R.string.lyrics_batch_translate_cancelled, lastTranslateCount))
    }

    companion object {
        private const val TAG = "BatchLyricsManager"
        const val WORK_FETCH_MISSING_NAME = "batch_fetch_missing_lyrics"
        const val WORK_TRANSLATE_ALL_NAME = "batch_translate_all_lyrics"
        private const val REMOTE_FETCH_SPACING_MS = 350L
        private const val TRANSLATE_SPACING_MS = 650L
        private const val MAX_CONSECUTIVE_TRANSLATE_FAILURES = 3
    }
}
