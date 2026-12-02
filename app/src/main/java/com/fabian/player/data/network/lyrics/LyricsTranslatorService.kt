package com.fabian.player.data.network.lyrics

import android.content.Context
import com.fabian.player.data.model.Lyrics
import com.fabian.player.data.model.SyncedLine
import com.fabian.player.utils.MultiLangRomanizer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Result of translating a song's lyrics and generating phonetic pronunciation. */
data class LyricsTranslationOutcome(
    val lyrics: Lyrics,
    val usedGemini: Boolean,
    val fromCache: Boolean = false,
    val fallbackReason: String? = null,
    val skippedSameLanguage: Boolean = false
)

internal data class LineFilterResult(
    val linesToTranslate: List<Pair<Int, String>>,
    val skippedTargetLanguageCount: Int
)

internal data class TranslatedLyricLine(
    val index: Int,
    val romanization: String?,
    val translation: String?
)

internal enum class ScriptBucket {
    JAPANESE,
    KOREAN,
    CHINESE,
    CYRILLIC,
    ARABIC,
    DEVANAGARI,
    THAI,
    GREEK,
    LATIN,
    MIXED,
    OTHER
}

internal data class ScriptSegment(
    val text: String,
    val bucket: ScriptBucket,
    val isTranslatable: Boolean
)

internal data class FreeTranslateResult(
    val text: String,
    val detectedSourceLang: String? = null
)

/**
 * Translates synced and plain song lyrics into the user's target language and generates
 * phonetic pronunciation (e.g. Romaji for Japanese, Revised Romanization for Korean) using the
 * Gemini API with the model and API key configured in AI settings, with automatic retry/failover
 * and a multi-endpoint multilingual free translation fallback plus local [MultiLangRomanizer].
 */
@Singleton
class LyricsTranslatorService @Inject constructor(
    @ApplicationContext private val context: Context,
    baseOkHttpClient: OkHttpClient,
    private val json: Json
) {
    private val httpClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val cacheDir: File by lazy {
        File(context.filesDir, CACHE_DIR_NAME).apply { mkdirs() }
    }

    private val freeRequestMutex = Mutex()

    @Volatile
    private var lastFreeRequestAtMs: Long = 0L

    private val endpointCooldownUntilMs = ConcurrentHashMap<FreeTranslatorEndpoint, Long>()
    private val textHashIndexByLang = ConcurrentHashMap<String, ConcurrentHashMap<String, File>>()

    private enum class FreeTranslatorEndpoint {
        GOOGLE_G_API,
        GOOGLE_COM,
        GOOGLE_CLIENTS5,
        LINGVA_ML
    }

    private class GeminiHttpException(
        val code: Int,
        message: String,
        val retryAfterMs: Long? = null
    ) : IOException(message)

    private class TranslatorRateLimitException(
        message: String
    ) : IOException(message)

    suspend fun translateLyrics(
        songId: String,
        title: String,
        artist: String,
        lyrics: Lyrics,
        targetLanguageCode: String,
        geminiApiKey: String,
        geminiModel: String = DEFAULT_GEMINI_MODEL,
        forceRefresh: Boolean = false
    ): Result<LyricsTranslationOutcome> = withContext(Dispatchers.IO) {
        val linesToTranslate = extractTranslatableLines(lyrics)
        if (linesToTranslate.isEmpty()) {
            return@withContext Result.success(
                LyricsTranslationOutcome(lyrics = lyrics, usedGemini = false, fromCache = true)
            )
        }

        val normalizedLang = targetLanguageCode.trim().ifBlank { "es" }
        val entireLyricsHasKana = linesToTranslate.any { (_, text) ->
            MultiLangRomanizer.isJapanese(text, entireLyricsHasKana = false)
        }
        val filterResult = filterLinesNeedingTranslation(
            lines = linesToTranslate,
            targetLanguageCode = normalizedLang,
            entireLyricsHasKana = entireLyricsHasKana
        )
        if (filterResult.linesToTranslate.isEmpty()) {
            val cleanLyrics = stripTranslations(lyrics)
            return@withContext Result.success(
                LyricsTranslationOutcome(
                    lyrics = cleanLyrics,
                    usedGemini = false,
                    fromCache = filterResult.skippedTargetLanguageCount == 0,
                    skippedSameLanguage = filterResult.skippedTargetLanguageCount > 0
                )
            )
        }

        val trimmedKey = geminiApiKey.trim()
        val resolvedModel = sanitizeModelId(geminiModel)

        if (forceRefresh) {
            clearCacheForSong(songId, normalizedLang)
        } else {
            val cached = findCachedTranslation(
                songId = songId,
                targetLanguageCode = normalizedLang,
                lyrics = lyrics,
                geminiApiKey = trimmedKey,
                geminiModel = resolvedModel
            )
            if (cached != null) {
                return@withContext Result.success(
                    LyricsTranslationOutcome(
                        lyrics = cached,
                        usedGemini = trimmedKey.isNotEmpty(),
                        fromCache = true
                    )
                )
            }
        }

        val hash = contentHash(lyrics)
        val cacheFile = cacheFileFor(
            songId = songId,
            targetLang = normalizedLang,
            fingerprint = fingerprintLyrics(
                lyrics = lyrics,
                useGemini = trimmedKey.isNotEmpty(),
                geminiModel = resolvedModel
            ),
            contentHash = hash
        )

        val baseLyrics = stripTranslations(lyrics)
        val linesForApi = filterResult.linesToTranslate

        // Deduplicate identical lines (choruses/refrains) to cut API usage and avoid rate limits.
        val uniqueTexts = linesForApi.map { it.second }.distinct()
        val uniqueLines = uniqueTexts.mapIndexed { idx, text -> idx to text }

        if (trimmedKey.isNotEmpty()) {
            try {
                val uniqueTranslated = translateAllChunksWithGemini(
                    title = title,
                    artist = artist,
                    uniqueLines = uniqueLines,
                    targetLanguageCode = normalizedLang,
                    model = resolvedModel,
                    apiKey = trimmedKey,
                    entireLyricsHasKana = entireLyricsHasKana
                )
                val expanded = expandUniqueTranslations(linesForApi, uniqueTexts, uniqueTranslated)
                val updatedLyrics = applyTranslationsToLyrics(
                    lyrics = baseLyrics,
                    translated = expanded,
                    entireLyricsHasKana = entireLyricsHasKana,
                    targetLanguageCode = normalizedLang
                )
                writeCachedLyrics(cacheFile, updatedLyrics, normalizedLang)
                return@withContext Result.success(
                    LyricsTranslationOutcome(
                        lyrics = updatedLyrics,
                        usedGemini = true,
                        fromCache = false
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Gemini translation failed; falling back to free translator")
                val fallbackReason = summarizeGeminiFailure(e)
                return@withContext runCatching {
                    val uniqueFallback = translateAllChunksFree(
                        lines = uniqueLines,
                        targetLanguageCode = normalizedLang,
                        entireLyricsHasKana = entireLyricsHasKana
                    )
                    val expanded = expandUniqueTranslations(linesForApi, uniqueTexts, uniqueFallback)
                    val updatedLyrics = applyTranslationsToLyrics(
                        lyrics = baseLyrics,
                        translated = expanded,
                        entireLyricsHasKana = entireLyricsHasKana,
                        targetLanguageCode = normalizedLang
                    )
                    val freeCache = cacheFileFor(
                        songId = songId,
                        targetLang = normalizedLang,
                        fingerprint = fingerprintLyrics(lyrics, useGemini = false),
                        contentHash = hash
                    )
                    writeCachedLyrics(freeCache, updatedLyrics, normalizedLang)
                    LyricsTranslationOutcome(
                        lyrics = updatedLyrics,
                        usedGemini = false,
                        fromCache = false,
                        fallbackReason = fallbackReason
                    )
                }
            }
        }

        runCatching {
            val uniqueFallback = translateAllChunksFree(
                lines = uniqueLines,
                targetLanguageCode = normalizedLang,
                entireLyricsHasKana = entireLyricsHasKana
            )
            val expanded = expandUniqueTranslations(linesForApi, uniqueTexts, uniqueFallback)
            val updatedLyrics = applyTranslationsToLyrics(
                lyrics = baseLyrics,
                translated = expanded,
                entireLyricsHasKana = entireLyricsHasKana,
                targetLanguageCode = normalizedLang
            )
            writeCachedLyrics(cacheFile, updatedLyrics, normalizedLang)
            LyricsTranslationOutcome(
                lyrics = updatedLyrics,
                usedGemini = false,
                fromCache = false
            )
        }
    }

    fun clearCacheForSong(songId: String) {
        val prefix = "${safeFilePart(songId)}_"
        cacheDir.listFiles { file -> file.name.startsWith(prefix) }?.forEach { it.delete() }
        textHashIndexByLang.values.forEach { langIndex ->
            langIndex.entries.removeIf { (_, file) -> file.name.startsWith(prefix) }
        }
    }

    private fun clearCacheForSong(songId: String, targetLang: String) {
        val prefix = "${safeFilePart(songId)}_${safeFilePart(targetLang)}_"
        cacheDir.listFiles { file -> file.name.startsWith(prefix) }?.forEach { it.delete() }
        textHashIndexByLang[safeFilePart(targetLang)]?.entries?.removeIf { (_, file) ->
            file.name.startsWith(prefix)
        }
    }

    fun clearAllCache() {
        cacheDir.listFiles()?.forEach { it.delete() }
        textHashIndexByLang.clear()
    }

    private suspend fun translateAllChunksWithGemini(
        title: String,
        artist: String,
        uniqueLines: List<Pair<Int, String>>,
        targetLanguageCode: String,
        model: String,
        apiKey: String,
        entireLyricsHasKana: Boolean
    ): Map<Int, TranslatedLyricLine> {
        val modelsToTry = buildGeminiModelFallbackChain(model)
        val results = mutableMapOf<Int, TranslatedLyricLine>()
        val chunks = uniqueLines.chunked(GEMINI_CHUNK_SIZE)
        var activeModelIndex = 0
        var lastException: Exception? = null

        for ((chunkIdx, chunk) in chunks.withIndex()) {
            if (chunkIdx > 0) {
                delay(GEMINI_CHUNK_SPACING_MS)
            }
            var chunkSucceeded = false
            while (activeModelIndex < modelsToTry.size && !chunkSucceeded) {
                val candidateModel = modelsToTry[activeModelIndex]
                try {
                    val parsed = executeGeminiChunkWithRetry(
                        title = title,
                        artist = artist,
                        chunk = chunk,
                        targetLanguageCode = targetLanguageCode,
                        model = candidateModel,
                        apiKey = apiKey
                    )
                    parsed.forEach { entry -> results[entry.index] = entry }
                    chunkSucceeded = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GeminiHttpException) {
                    lastException = e
                    // Invalid API key / malformed request shouldn't retry other models.
                    if (e.code in listOf(400, 401, 403)) {
                        throw e
                    }
                    Timber.tag(TAG).w(
                        "Gemini model $candidateModel failed chunk $chunkIdx (${e.message}); trying fallback model if available"
                    )
                    activeModelIndex++
                } catch (e: Exception) {
                    lastException = e
                    Timber.tag(TAG).w(e, "Gemini model $candidateModel error on chunk $chunkIdx")
                    activeModelIndex++
                }
            }

            if (!chunkSucceeded) {
                // If the very first chunk failed with zero translations, bubble up so we fall back cleanly.
                if (results.isEmpty()) {
                    throw lastException ?: IOException("Gemini translation failed")
                }
                Timber.tag(TAG).w(
                    "Gemini stopped after chunk ${chunkIdx - 1}; repairing remaining lines via fallback"
                )
                break
            }
        }

        if (results.isEmpty()) {
            throw lastException ?: IOException("Gemini returned no translated lines")
        }

        // Post-validate Gemini output: repair any omitted lines, untranslated foreign-script lines,
        // or secondary-language lines copied verbatim by using the multilingual fallback.
        val linesNeedingRepair = uniqueLines.filter { (idx, originalText) ->
            if (!hasTranslatableWords(originalText)) return@filter false
            if (isSegmentAlreadyInTargetLanguage(originalText, targetLanguageCode, entireLyricsHasKana)) {
                return@filter false
            }
            val entry = results[idx]
            val candidate = entry?.translation?.trim().orEmpty()
            if (candidate.isEmpty()) {
                true
            } else {
                containsUntranslatedForeignScript(candidate, targetLanguageCode) ||
                    isEffectivelyUnchanged(originalText, candidate)
            }
        }

        if (linesNeedingRepair.isNotEmpty()) {
            runCatching {
                val repaired = translateAllChunksFree(
                    lines = linesNeedingRepair,
                    targetLanguageCode = targetLanguageCode,
                    entireLyricsHasKana = entireLyricsHasKana
                )
                repaired.forEach { (idx, repairedEntry) ->
                    val existing = results[idx]
                    val repairedText = repairedEntry.translation?.trim()
                    if (!repairedText.isNullOrEmpty() && !isEffectivelyUnchanged(
                            uniqueLines.firstOrNull { it.first == idx }?.second.orEmpty(),
                            repairedText
                        )
                    ) {
                        results[idx] = TranslatedLyricLine(
                            index = idx,
                            romanization = existing?.romanization ?: repairedEntry.romanization,
                            translation = repairedText
                        )
                    } else if (existing == null || existing.translation.isNullOrBlank()) {
                        results[idx] = repairedEntry
                    }
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Timber.tag(TAG).w(error, "Post-validation repair of missed Gemini lines failed")
            }
        }

        return results
    }

    private suspend fun executeGeminiChunkWithRetry(
        title: String,
        artist: String,
        chunk: List<Pair<Int, String>>,
        targetLanguageCode: String,
        model: String,
        apiKey: String
    ): List<TranslatedLyricLine> {
        val endpoint = geminiEndpointForModel(model)
        val requestJson = buildGeminiRequestBody(
            title = title,
            artist = artist,
            lines = chunk,
            targetLanguageCode = targetLanguageCode
        )

        var attempt = 0
        var lastError: Exception? = null
        while (attempt < GEMINI_MAX_ATTEMPTS_PER_MODEL) {
            attempt++
            var retryWaitMs: Long? = null
            try {
                val request = Request.Builder()
                    .url(endpoint)
                    .header("x-goog-api-key", apiKey)
                    .header("Content-Type", "application/json")
                    .post(requestJson.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                val parsedResult = httpClient.newCall(request).execute().use { response ->
                    val body = response.body.string()
                    if (!response.isSuccessful) {
                        val apiMessage = extractGeminiErrorMessage(body)
                        val retryAfterMs = parseRetryAfterMs(response.header("Retry-After"))
                        val ex = GeminiHttpException(
                            code = response.code,
                            message = "HTTP ${response.code}${apiMessage?.let { ": $it" } ?: ""}",
                            retryAfterMs = retryAfterMs
                        )
                        if (response.code in RETRYABLE_HTTP_CODES && attempt < GEMINI_MAX_ATTEMPTS_PER_MODEL) {
                            lastError = ex
                            retryWaitMs = retryAfterMs ?: (GEMINI_RETRY_BASE_MS * (1L shl (attempt - 1)))
                            return@use null
                        }
                        throw ex
                    }
                    parseGeminiResponse(body)
                }
                if (parsedResult != null) {
                    return parsedResult
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: GeminiHttpException) {
                if (e.code !in RETRYABLE_HTTP_CODES || attempt >= GEMINI_MAX_ATTEMPTS_PER_MODEL) {
                    throw e
                }
                lastError = e
                retryWaitMs = e.retryAfterMs ?: (GEMINI_RETRY_BASE_MS * (1L shl (attempt - 1)))
            } catch (e: IOException) {
                lastError = e
                if (attempt >= GEMINI_MAX_ATTEMPTS_PER_MODEL) throw e
                retryWaitMs = GEMINI_RETRY_BASE_MS * (1L shl (attempt - 1))
            }
            if (retryWaitMs != null) {
                delay(retryWaitMs.coerceIn(500L, MAX_RETRY_WAIT_MS))
            }
        }
        throw lastError ?: IOException("Gemini request failed after retries")
    }

    private suspend fun translateAllChunksFree(
        lines: List<Pair<Int, String>>,
        targetLanguageCode: String,
        entireLyricsHasKana: Boolean
    ): Map<Int, TranslatedLyricLine> {
        val results = mutableMapOf<Int, TranslatedLyricLine>()
        val segmentCache = HashMap<String, FreeTranslateResult>()

        val mixedLines = mutableListOf<Pair<Int, String>>()
        val otherLines = mutableListOf<Pair<Int, String>>()
        val bucketedLines = LinkedHashMap<ScriptBucket, MutableList<Pair<Int, String>>>()

        lines.forEach { pair ->
            when (val bucket = classifyScriptBucket(pair.second)) {
                ScriptBucket.MIXED -> mixedLines.add(pair)
                ScriptBucket.OTHER -> otherLines.add(pair)
                else -> bucketedLines.getOrPut(bucket) { mutableListOf() }.add(pair)
            }
        }

        // Vocalizations / pure punctuation / numbers don't need network translation.
        otherLines.forEach { (index, originalText) ->
            results[index] = TranslatedLyricLine(
                index = index,
                romanization = null,
                translation = originalText.trim().takeIf { it.isNotEmpty() }
            )
        }

        // Batch only within the SAME script bucket so two languages with different scripts
        // never pollute Google's single source-language auto-detection for the batch.
        for ((_, scriptLines) in bucketedLines) {
            val batches = chunkByCountAndChars(scriptLines, FREE_CHUNK_SIZE, FREE_CHUNK_MAX_CHARS)
            for (batch in batches) {
                val sanitizedTexts = batch.map { (_, text) ->
                    text.replace('\n', ' ').replace('\r', ' ').trim()
                }
                val batchTranslations: List<String?>? = if (batch.size > 1) {
                    runCatching {
                        val joined = sanitizedTexts.joinToString("\n")
                        val translated = callFreeTranslatorWithFailover(joined, targetLanguageCode)
                        val split = translated.text.split('\n').map { it.trim() }
                        if (split.size == batch.size) split else null
                    }.getOrElse { error ->
                        if (error is CancellationException) throw error
                        null
                    }
                } else {
                    null
                }

                batch.forEachIndexed { pos, (index, originalText) ->
                    val batchCandidate = batchTranslations?.getOrNull(pos)?.trim()
                    val needsIndividualCheck = batchCandidate.isNullOrBlank() ||
                        (hasTranslatableWords(originalText) && isEffectivelyUnchanged(originalText, batchCandidate)) ||
                        containsUntranslatedForeignScript(batchCandidate, targetLanguageCode)

                    val finalTranslation = if (needsIndividualCheck) {
                        translateSingleLineMultilingual(
                            line = originalText,
                            targetLanguageCode = targetLanguageCode,
                            segmentCache = segmentCache
                        )
                    } else {
                        batchCandidate
                    }

                    val romanization = romanizeMixedAware(
                        text = originalText,
                        entireLyricsHasKana = entireLyricsHasKana,
                        targetLanguageCode = targetLanguageCode
                    )
                    results[index] = TranslatedLyricLine(
                        index = index,
                        romanization = romanization,
                        translation = finalTranslation?.takeIf { it.isNotBlank() }
                    )
                }
            }
        }

        // Mixed-script lines (e.g. Japanese + English or Korean + English in the same line)
        // are first translated as a full sentence to preserve grammar, falling back to segment-by-segment only if needed.
        for ((index, originalText) in mixedLines) {
            val finalTranslation = translateSingleLineMultilingual(
                line = originalText,
                targetLanguageCode = targetLanguageCode,
                segmentCache = segmentCache
            )
            val romanization = romanizeMixedAware(
                text = originalText,
                entireLyricsHasKana = entireLyricsHasKana,
                targetLanguageCode = targetLanguageCode
            )
            results[index] = TranslatedLyricLine(
                index = index,
                romanization = romanization,
                translation = finalTranslation?.takeIf { it.isNotBlank() }
            )
        }

        return results
    }

    private suspend fun translateSingleLineMultilingual(
        line: String,
        targetLanguageCode: String,
        segmentCache: MutableMap<String, FreeTranslateResult>
    ): String? {
        val clean = line.replace('\n', ' ').replace('\r', ' ').trim()
        if (clean.isEmpty()) return null
        if (!hasTranslatableWords(clean)) return clean

        val targetBase = normalizeBaseLanguage(targetLanguageCode)
        if (isSegmentAlreadyInTargetLanguage(clean, targetLanguageCode)) return null

        val scriptBucket = classifyScriptBucket(clean)

        // Translate the full line in context first so mixed-script phrases (e.g. English words
        // inside Japanese or Korean grammar) keep natural sentence order and meaning.
        val wholeResult = translateSegmentCached(clean, targetLanguageCode, segmentCache)
        val wholeText = wholeResult.text.trim()
        val wholeLooksComplete = wholeText.isNotEmpty() &&
            !isEffectivelyUnchanged(clean, wholeText) &&
            !containsUntranslatedForeignScript(wholeText, targetLanguageCode) &&
            (scriptBucket != ScriptBucket.MIXED ||
                !hasVerbatimUntranslatedLatinPhrase(clean, wholeText, targetLanguageCode))
        if (wholeLooksComplete) {
            return normalizeTranslationSentenceStart(wholeText, clean)
        }

        if (scriptBucket == ScriptBucket.MIXED) {
            val segments = splitIntoScriptSegments(clean)
            if (segments.size > 1) {
                val rebuilt = StringBuilder()
                for (segment in segments) {
                    if (!segment.isTranslatable) {
                        rebuilt.append(segment.text)
                        continue
                    }
                    val trimmedSeg = segment.text.trim()
                    if (trimmedSeg.isEmpty()) {
                        rebuilt.append(segment.text)
                        continue
                    }
                    val leadingSpace = segment.text.takeWhile { it.isWhitespace() }
                    val trailingSpace = segment.text.takeLastWhile { it.isWhitespace() }
                    val rawTranslatedSeg = when {
                        segment.bucket == ScriptBucket.LATIN -> {
                            if (isSegmentAlreadyInTargetLanguage(trimmedSeg, targetLanguageCode)) {
                                trimmedSeg
                            } else {
                                translateLatinClauseOrLine(trimmedSeg, targetLanguageCode, segmentCache)
                            }
                        }
                        isScriptAlreadyInTargetLanguage(trimmedSeg, segment.bucket, targetLanguageCode) -> trimmedSeg
                        else -> translateSegmentCached(trimmedSeg, targetLanguageCode, segmentCache).text
                    }.trim()

                    val shouldLowercaseMidSentence = rebuilt.any { it.isLetter() } &&
                        rebuilt.trimEnd().lastOrNull() !in setOf('.', '!', '?') &&
                        rawTranslatedSeg.length > 1 &&
                        rawTranslatedSeg[0].isUpperCase() &&
                        rawTranslatedSeg[1].isLowerCase()
                    val translatedSeg = if (shouldLowercaseMidSentence) {
                        rawTranslatedSeg.replaceFirstChar { it.lowercase(Locale.ROOT) }
                    } else {
                        rawTranslatedSeg
                    }

                    if (leadingSpace.isNotEmpty()) {
                        rebuilt.append(leadingSpace)
                    } else if (rebuilt.isNotEmpty() && !rebuilt.last().isWhitespace() &&
                        translatedSeg.firstOrNull()?.isLetterOrDigit() == true &&
                        rebuilt.last().isLetterOrDigit()
                    ) {
                        rebuilt.append(' ')
                    }
                    rebuilt.append(translatedSeg)
                    if (trailingSpace.isNotEmpty()) {
                        rebuilt.append(trailingSpace)
                    }
                }
                val assembled = rebuilt.toString().replace(Regex(" {2,}"), " ").trim()
                if (assembled.isNotEmpty() && !containsUntranslatedForeignScript(assembled, targetLanguageCode)) {
                    return normalizeTranslationSentenceStart(assembled, clean)
                }
            }
        }

        if (wholeText.isNotEmpty() &&
            !isEffectivelyUnchanged(clean, wholeText) &&
            !containsUntranslatedForeignScript(wholeText, targetLanguageCode)
        ) {
            return normalizeTranslationSentenceStart(wholeText, clean)
        }

        // If the line came back unchanged AND the translator thinks it's already in targetBase,
        // check whether the line contains a second Latin language (code-switching) inside clauses/halves.
        val detected = wholeResult.detectedSourceLang?.let(::normalizeBaseLanguage)
        if (detected == null || detected == targetBase) {
            val clauseTranslated = translateLatinClauseOrLine(clean, targetLanguageCode, segmentCache)
            if (!isEffectivelyUnchanged(clean, clauseTranslated)) {
                return normalizeTranslationSentenceStart(clauseTranslated, clean)
            }
        }

        return wholeText.ifEmpty { clean }
    }

    private suspend fun translateLatinClauseOrLine(
        text: String,
        targetLanguageCode: String,
        segmentCache: MutableMap<String, FreeTranslateResult>
    ): String {
        val targetBase = normalizeBaseLanguage(targetLanguageCode)
        if (isSegmentAlreadyInTargetLanguage(text, targetLanguageCode)) {
            return text
        }
        val direct = translateSegmentCached(text, targetLanguageCode, segmentCache)
        if (!isEffectivelyUnchanged(text, direct.text)) {
            return direct.text.trim()
        }
        val directLang = direct.detectedSourceLang?.let(::normalizeBaseLanguage)
        if (directLang != null && directLang != targetBase) {
            return direct.text.trim()
        }

        // 1. Try clause delimiters (commas, slashes, parentheses, dashes)
        val clauses = splitByClauseDelimiters(text)
        if (clauses.size > 1) {
            var anyChanged = false
            val rebuilt = StringBuilder()
            for (part in clauses) {
                if (!part.isTranslatable) {
                    rebuilt.append(part.text)
                    continue
                }
                val trimmed = part.text.trim()
                val accepted = if (isSegmentAlreadyInTargetLanguage(trimmed, targetLanguageCode)) {
                    trimmed
                } else {
                    val res = translateSegmentCached(trimmed, targetLanguageCode, segmentCache)
                    val partLang = res.detectedSourceLang?.let(::normalizeBaseLanguage)
                    if (partLang != null && partLang != targetBase && !isEffectivelyUnchanged(trimmed, res.text)) {
                        anyChanged = true
                        res.text.trim()
                    } else {
                        trimmed
                    }
                }
                val leading = part.text.takeWhile { it.isWhitespace() }
                val trailing = part.text.takeLastWhile { it.isWhitespace() }
                rebuilt.append(leading).append(accepted).append(trailing)
            }
            if (anyChanged) {
                return rebuilt.toString().replace(Regex(" {2,}"), " ").trim()
            }
        }

        // 2. For unpunctuated bilingual lines with >= 4 words, check midpoint split.
        val halves = splitAtMiddleWordBoundary(text)
        if (halves != null) {
            val (left, right) = halves
            val leftAlreadyTarget = isSegmentAlreadyInTargetLanguage(left, targetLanguageCode)
            val rightAlreadyTarget = isSegmentAlreadyInTargetLanguage(right, targetLanguageCode)
            if (leftAlreadyTarget && rightAlreadyTarget) {
                return text
            }
            val leftRes = if (leftAlreadyTarget) null else translateSegmentCached(left, targetLanguageCode, segmentCache)
            val rightRes = if (rightAlreadyTarget) null else translateSegmentCached(right, targetLanguageCode, segmentCache)
            val leftLang = leftRes?.detectedSourceLang?.let(::normalizeBaseLanguage)
            val rightLang = rightRes?.detectedSourceLang?.let(::normalizeBaseLanguage)
            val leftChanged = leftRes != null && leftLang != null && leftLang != targetBase && !isEffectivelyUnchanged(left, leftRes.text)
            val rightChanged = rightRes != null && rightLang != null && rightLang != targetBase && !isEffectivelyUnchanged(right, rightRes.text)
            if (leftChanged || rightChanged) {
                val resolvedLeft = if (leftChanged) leftRes!!.text.trim() else left
                val resolvedRight = if (rightChanged) rightRes!!.text.trim() else right
                return "$resolvedLeft $resolvedRight".trim()
            }
        }

        return direct.text.trim().ifEmpty { text }
    }

    private suspend fun translateSegmentCached(
        text: String,
        targetLanguageCode: String,
        segmentCache: MutableMap<String, FreeTranslateResult>
    ): FreeTranslateResult {
        val cacheKey = "$targetLanguageCode|$text"
        segmentCache[cacheKey]?.let { return it }
        val result = callFreeTranslatorWithFailover(text, targetLanguageCode)
        segmentCache[cacheKey] = result
        return result
    }

    private suspend fun callFreeTranslatorWithFailover(
        text: String,
        targetLanguageCode: String
    ): FreeTranslateResult {
        val endpoints = FreeTranslatorEndpoint.entries
        var lastError: Exception? = null

        for (round in 0 until 2) {
            val now = System.currentTimeMillis()
            val orderedEndpoints = endpoints.sortedBy { endpoint ->
                val until = endpointCooldownUntilMs[endpoint] ?: 0L
                if (until <= now) 0L else until - now
            }

            for (endpoint in orderedEndpoints) {
                val cooldownUntil = endpointCooldownUntilMs[endpoint] ?: 0L
                val remainingCooldown = cooldownUntil - System.currentTimeMillis()
                if (remainingCooldown > 0L) {
                    if (round == 0) continue
                    // On second round, wait briefly if cooldown is short (<= 2.5s), otherwise try anyway.
                    if (remainingCooldown <= 2500L) {
                        delay(remainingCooldown)
                    }
                }

                try {
                    return freeRequestMutex.withLock {
                        val elapsed = System.currentTimeMillis() - lastFreeRequestAtMs
                        if (elapsed in 0 until FREE_REQUEST_SPACING_MS) {
                            delay(FREE_REQUEST_SPACING_MS - elapsed)
                        }
                        try {
                            executeFreeEndpointCall(endpoint, text, targetLanguageCode)
                        } finally {
                            lastFreeRequestAtMs = System.currentTimeMillis()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TranslatorRateLimitException) {
                    lastError = e
                    endpointCooldownUntilMs[endpoint] = System.currentTimeMillis() + ENDPOINT_COOLDOWN_MS
                    Timber.tag(TAG).w("Free translator $endpoint rate-limited (${e.message}); rotating endpoint")
                    delay(350L)
                } catch (e: IOException) {
                    lastError = e
                    Timber.tag(TAG).w("Free translator $endpoint failed (${e.message}); trying next")
                }
            }
            if (round == 0) {
                delay(900L)
            }
        }

        throw lastError ?: IOException("All translation endpoints failed")
    }

    private fun executeFreeEndpointCall(
        endpoint: FreeTranslatorEndpoint,
        text: String,
        targetLanguageCode: String
    ): FreeTranslateResult {
        val request = when (endpoint) {
            FreeTranslatorEndpoint.GOOGLE_G_API, FreeTranslatorEndpoint.GOOGLE_COM -> {
                val host = if (endpoint == FreeTranslatorEndpoint.GOOGLE_G_API) {
                    "https://translate.googleapis.com/translate_a/single"
                } else {
                    "https://translate.google.com/translate_a/single"
                }
                val url = host.toHttpUrl().newBuilder()
                    .addQueryParameter("client", "gtx")
                    .addQueryParameter("sl", "auto")
                    .addQueryParameter("tl", targetLanguageCode)
                    .addQueryParameter("dt", "t")
                    .build()
                val formBody = FormBody.Builder()
                    .add("q", text)
                    .build()
                Request.Builder()
                    .url(url)
                    .header("User-Agent", FREE_TRANSLATOR_USER_AGENT)
                    .header("Accept", "application/json, text/plain, */*")
                    .post(formBody)
                    .build()
            }

            FreeTranslatorEndpoint.GOOGLE_CLIENTS5 -> {
                val url = "https://clients5.google.com/translate_a/t".toHttpUrl().newBuilder()
                    .addQueryParameter("client", "dict-chrome-ex")
                    .addQueryParameter("sl", "auto")
                    .addQueryParameter("tl", targetLanguageCode)
                    .build()
                val formBody = FormBody.Builder()
                    .add("q", text)
                    .build()
                Request.Builder()
                    .url(url)
                    .header("User-Agent", FREE_TRANSLATOR_USER_AGENT)
                    .header("Accept", "application/json, text/plain, */*")
                    .post(formBody)
                    .build()
            }

            FreeTranslatorEndpoint.LINGVA_ML -> {
                val encodedLang = URLEncoder.encode(targetLanguageCode, "UTF-8")
                val encodedText = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
                val url = "https://lingva.ml/api/v1/auto/$encodedLang/$encodedText"
                Request.Builder()
                    .url(url)
                    .header("User-Agent", FREE_TRANSLATOR_USER_AGENT)
                    .header("Accept", "application/json")
                    .get()
                    .build()
            }
        }

        httpClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            if (response.code == 429 || response.code == 403) {
                throw TranslatorRateLimitException("HTTP ${response.code}")
            }
            if (!response.isSuccessful) {
                throw IOException("Translator HTTP ${response.code}")
            }
            return when (endpoint) {
                FreeTranslatorEndpoint.GOOGLE_G_API,
                FreeTranslatorEndpoint.GOOGLE_COM -> parseGoogleTranslateResponseWithLang(body)
                FreeTranslatorEndpoint.GOOGLE_CLIENTS5 -> parseClients5TranslateResponse(body)
                FreeTranslatorEndpoint.LINGVA_ML -> parseLingvaTranslateResponse(body)
            }
        }
    }

    suspend fun findCachedTranslation(
        songId: String,
        targetLanguageCode: String,
        lyrics: Lyrics,
        geminiApiKey: String = "",
        geminiModel: String = DEFAULT_GEMINI_MODEL
    ): Lyrics? = withContext(Dispatchers.IO) {
        val lines = extractTranslatableLines(lyrics)
        if (lines.isEmpty()) return@withContext null
        val normalizedLang = targetLanguageCode.trim().ifBlank { "es" }
        val entireLyricsHasKana = lines.any { (_, text) ->
            MultiLangRomanizer.isJapanese(text, entireLyricsHasKana = false)
        }
        if (filterLinesNeedingTranslation(lines, normalizedLang, entireLyricsHasKana).linesToTranslate.isEmpty()) {
            return@withContext null
        }
        val trimmedKey = geminiApiKey.trim()
        val resolvedModel = sanitizeModelId(geminiModel)
        val hash = contentHash(lyrics)

        val primaryFingerprint = fingerprintLyrics(
            lyrics = lyrics,
            useGemini = trimmedKey.isNotEmpty(),
            geminiModel = resolvedModel
        )
        val altFingerprint = fingerprintLyrics(
            lyrics = lyrics,
            useGemini = trimmedKey.isEmpty(),
            geminiModel = resolvedModel
        )

        val primaryCacheFile = cacheFileFor(songId, normalizedLang, primaryFingerprint, hash)

        // 1. Direct match with current model / mode (v4 schema)
        readCachedLyrics(primaryCacheFile)?.let { cached ->
            val projected = reprojectCachedTranslations(cached, lyrics) ?: backfillPlainFromSynced(cached)
            return@withContext projected
        }

        // 2. Direct match with alternative mode (free vs gemini, v4 schema)
        readCachedLyrics(cacheFileFor(songId, normalizedLang, altFingerprint, hash))?.let { cached ->
            val projected = reprojectCachedTranslations(cached, lyrics) ?: backfillPlainFromSynced(cached)
            writeCachedLyrics(primaryCacheFile, projected, normalizedLang)
            return@withContext projected
        }

        val targetTextHash = normalizedTextHash(lyrics)
        val targetLineTexts = extractNormalizedLineTexts(lyrics)

        // 3. Any cached file for this song and targetLang across schema versions (v1..v4) matching
        // exact contentHash OR timestamp/format-invariant normalized lyrics text.
        val songLangPrefix = "${safeFilePart(songId)}_${safeFilePart(normalizedLang)}_"
        val hashSuffix = "_${hash}.json"
        val songFiles = cacheDir.listFiles { file ->
            file.name.startsWith(songLangPrefix) && file.name.endsWith(".json")
        }.orEmpty()

        val exactSongCandidate = songFiles.firstNotNullOfOrNull { file ->
            readCachedLyrics(file)?.takeIf { parsed ->
                file.name.endsWith(hashSuffix) || contentHash(stripTranslations(parsed)) == hash
            }
        }
        if (exactSongCandidate != null) {
            val projected = reprojectCachedTranslations(exactSongCandidate, lyrics)
                ?: backfillPlainFromSynced(exactSongCandidate)
            writeCachedLyrics(primaryCacheFile, projected, normalizedLang)
            return@withContext projected
        }

        val textMatchedSongCandidate = songFiles.firstNotNullOfOrNull { file ->
            readCachedLyrics(file)?.takeIf { parsed ->
                normalizedTextHash(parsed) == targetTextHash ||
                    extractNormalizedLineTexts(parsed) == targetLineTexts
            }
        }
        if (textMatchedSongCandidate != null) {
            reprojectCachedTranslations(textMatchedSongCandidate, lyrics)?.let { projected ->
                writeCachedLyrics(primaryCacheFile, projected, normalizedLang)
                return@withContext projected
            }
        }

        // 4. Cross-songId fallback for the exact targetLang (e.g. MediaStore songId changed after update/rescan)
        val langMarker = "_${safeFilePart(normalizedLang)}_"
        val hashFallbackCandidate = cacheDir.listFiles { file ->
            file.name.contains(langMarker) && file.name.endsWith(hashSuffix)
        }?.firstNotNullOfOrNull { readCachedLyrics(it) }
        if (hashFallbackCandidate != null) {
            val projected = reprojectCachedTranslations(hashFallbackCandidate, lyrics)
                ?: backfillPlainFromSynced(hashFallbackCandidate)
            writeCachedLyrics(primaryCacheFile, projected, normalizedLang)
            return@withContext projected
        }

        val langIndex = getOrBuildLangTextHashIndex(normalizedLang)
        val indexedFile = langIndex[targetTextHash]?.takeIf { it.isFile }
        val textFallbackCandidate = indexedFile?.let { readCachedLyrics(it) }
        if (textFallbackCandidate != null) {
            reprojectCachedTranslations(textFallbackCandidate, lyrics)?.let { projected ->
                writeCachedLyrics(primaryCacheFile, projected, normalizedLang)
                return@withContext projected
            }
        }

        null
    }

    private fun getOrBuildLangTextHashIndex(normalizedLang: String): ConcurrentHashMap<String, File> {
        val safeLang = safeFilePart(normalizedLang)
        textHashIndexByLang[safeLang]?.let { return it }
        val built = ConcurrentHashMap<String, File>()
        val langMarker = "_${safeLang}_"
        cacheDir.listFiles { file ->
            file.name.contains(langMarker) && file.name.endsWith(".json")
        }?.sortedByDescending { it.lastModified() }?.forEach { file ->
            val parsed = readCachedLyrics(file) ?: return@forEach
            val textHash = normalizedTextHash(parsed)
            if (textHash.isNotEmpty()) {
                built.putIfAbsent(textHash, file)
            }
        }
        return textHashIndexByLang.putIfAbsent(safeLang, built) ?: built
    }

    private fun cacheFileFor(
        songId: String,
        targetLang: String,
        fingerprint: String,
        contentHash: String
    ): File = File(
        cacheDir,
        "${safeFilePart(songId)}_${safeFilePart(targetLang)}_${CACHE_SCHEMA_TAG}_${fingerprint}_$contentHash.json"
    )

    private fun readCachedLyrics(file: File): Lyrics? {
        if (!file.isFile) return null
        val parsed = runCatching {
            json.decodeFromString<Lyrics>(file.readText())
        }.getOrNull() ?: return null
        val hasTranslation = parsed.synced?.any { !it.translation.isNullOrBlank() } == true ||
            parsed.plainTranslations?.any { !it.isNullOrBlank() } == true
        return if (hasTranslation) parsed else null
    }

    private fun writeCachedLyrics(file: File, lyrics: Lyrics, normalizedLang: String? = null) {
        runCatching {
            val encoded = json.encodeToString(lyrics)
            val tmpFile = File(file.parentFile, "${file.name}.tmp")
            tmpFile.writeText(encoded)
            if (!tmpFile.renameTo(file)) {
                file.writeText(encoded)
                tmpFile.delete()
            }
            val safeLang = normalizedLang?.let(::safeFilePart)
            if (safeLang != null) {
                val textHash = normalizedTextHash(lyrics)
                if (textHash.isNotEmpty()) {
                    textHashIndexByLang[safeLang]?.put(textHash, file)
                }
            }
        }.onFailure { Timber.tag(TAG).w(it, "Failed to persist translated lyrics cache") }
    }

    companion object {
        private const val TAG = "LyricsTranslator"
        private const val CACHE_DIR_NAME = "lyrics_translations"
        private const val CACHE_SCHEMA_TAG = "v4"
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        private val VALID_MODEL_REGEX = Regex("^[A-Za-z0-9._-]{1,80}$")
        private const val GEMINI_CHUNK_SIZE = 45
        private const val GEMINI_CHUNK_SPACING_MS = 350L
        private const val GEMINI_MAX_ATTEMPTS_PER_MODEL = 3
        private const val GEMINI_RETRY_BASE_MS = 1200L
        private const val MAX_RETRY_WAIT_MS = 8000L
        private const val FREE_CHUNK_SIZE = 10
        private const val FREE_CHUNK_MAX_CHARS = 900
        private const val FREE_REQUEST_SPACING_MS = 280L
        private const val ENDPOINT_COOLDOWN_MS = 60_000L
        private val RETRYABLE_HTTP_CODES = setOf(429, 500, 502, 503, 504)
        private const val FREE_TRANSLATOR_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val CLAUSE_DELIMITER_REGEX = Regex("""(\s*[,;/()\[\]—–|]\s*|\s+-\s+)""")

        internal fun sanitizeModelId(model: String?): String {
            val trimmed = model?.trim().orEmpty()
            return if (VALID_MODEL_REGEX.matches(trimmed)) trimmed else DEFAULT_GEMINI_MODEL
        }

        internal fun geminiEndpointForModel(model: String?): String {
            val safeModel = sanitizeModelId(model)
            return "https://generativelanguage.googleapis.com/v1beta/models/$safeModel:generateContent"
        }

        internal fun buildGeminiModelFallbackChain(primaryModel: String): List<String> {
            val primary = sanitizeModelId(primaryModel)
            return buildList {
                add(primary)
                if (primary != "gemini-2.5-flash-lite") add("gemini-2.5-flash-lite")
                if (primary != DEFAULT_GEMINI_MODEL) add(DEFAULT_GEMINI_MODEL)
            }
        }

        internal fun extractTranslatableLines(lyrics: Lyrics): List<Pair<Int, String>> {
            val synced = lyrics.synced
            if (!synced.isNullOrEmpty()) {
                return synced.mapIndexedNotNull { index, line ->
                    line.line.trim().takeIf { it.isNotEmpty() }?.let { index to it }
                }
            }
            val plain = lyrics.plain
            if (!plain.isNullOrEmpty()) {
                return plain.mapIndexedNotNull { index, line ->
                    val primary = line.lineSequence().firstOrNull()?.trim().orEmpty()
                    primary.takeIf { it.isNotEmpty() }?.let { index to it }
                }
            }
            return emptyList()
        }

        private fun expandUniqueTranslations(
            linesToTranslate: List<Pair<Int, String>>,
            uniqueTexts: List<String>,
            uniqueTranslated: Map<Int, TranslatedLyricLine>
        ): Map<Int, TranslatedLyricLine> {
            val byText = HashMap<String, TranslatedLyricLine>(uniqueTexts.size)
            uniqueTexts.forEachIndexed { uIdx, text ->
                uniqueTranslated[uIdx]?.let { byText[text] = it }
            }
            val expanded = HashMap<Int, TranslatedLyricLine>(linesToTranslate.size)
            linesToTranslate.forEach { (origIndex, text) ->
                val match = byText[text]
                if (match != null) {
                    expanded[origIndex] = match.copy(index = origIndex)
                }
            }
            return expanded
        }

        internal fun buildGeminiRequestBody(
            title: String,
            artist: String,
            lines: List<Pair<Int, String>>,
            targetLanguageCode: String
        ): String {
            val languageName = Locale.forLanguageTag(targetLanguageCode)
                .getDisplayLanguage(Locale.ENGLISH)
                .takeIf { it.isNotBlank() && it != targetLanguageCode }
                ?: targetLanguageCode

            val payloadLines = JSONArray().apply {
                lines.forEach { (index, text) ->
                    put(JSONObject().apply {
                        put("index", index)
                        put("text", text)
                    })
                }
            }

            val prompt = buildString {
                appendLine("You are an expert song lyric translator and phonetic transcriber.")
                appendLine("Song: \"$title\" by \"$artist\".")
                appendLine("Target language: $languageName (ISO code: $targetLanguageCode).")
                appendLine("CRITICAL MULTILINGUAL RULE: Songs frequently mix TWO OR MORE languages across different lines OR within the same line (for example, English mixed with Spanish, Japanese, Korean, French, etc.). You MUST translate EVERY non-$languageName word, phrase, and line into $languageName — NEVER leave secondary-language lines or inline English/foreign phrases untranslated.")
                appendLine("For each object in the input JSON array:")
                appendLine("1. Preserve the exact \"index\" integer.")
                appendLine("2. Set \"translation\" to a natural, expressive translation of \"text\" into $languageName, translating ALL languages present in the line. If \"text\" is already completely in $languageName with no foreign words, set \"translation\" to \"\" so it is not duplicated.")
                appendLine("3. Set \"romanization\" to an intuitive phonetic pronunciation written so a $languageName speaker knows how \"text\" sounds when sung (adapted to $languageName phonetics — e.g. for target Spanish: Russian \"Привет\" -> \"priviet\", Japanese \"東京\" -> \"tōkyō\", English \"I love you\" -> \"ai lov yu\"). Only set \"romanization\" to \"\" if the entire \"text\" is already written in $languageName.")
                appendLine()
                appendLine("Input lines:")
                append(payloadLines.toString())
            }

            val responseSchema = JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("lines", JSONObject().apply {
                        put("type", "ARRAY")
                        put("items", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("index", JSONObject().apply { put("type", "INTEGER") })
                                put("romanization", JSONObject().apply { put("type", "STRING") })
                                put("translation", JSONObject().apply { put("type", "STRING") })
                            })
                            put("required", JSONArray().apply {
                                put("index")
                                put("translation")
                            })
                        })
                    })
                })
                put("required", JSONArray().apply { put("lines") })
            }

            val safetySettings = JSONArray().apply {
                listOf(
                    "HARM_CATEGORY_HARASSMENT",
                    "HARM_CATEGORY_HATE_SPEECH",
                    "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                    "HARM_CATEGORY_DANGEROUS_CONTENT"
                ).forEach { category ->
                    put(JSONObject().apply {
                        put("category", category)
                        put("threshold", "BLOCK_NONE")
                    })
                }
            }

            return JSONObject().apply {
                put("contents", JSONArray().apply {
                    put(JSONObject().apply {
                        put("parts", JSONArray().apply {
                            put(JSONObject().apply { put("text", prompt) })
                        })
                    })
                })
                put("safetySettings", safetySettings)
                put("generationConfig", JSONObject().apply {
                    put("responseMimeType", "application/json")
                    put("responseSchema", responseSchema)
                })
            }.toString()
        }

        internal fun parseGeminiResponse(responseBody: String): List<TranslatedLyricLine> {
            val root = JSONObject(responseBody)
            val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason")
                ?.takeIf { it.isNotBlank() }
            val candidates = root.optJSONArray("candidates")
                ?: throw IOException(blockReason?.let { "Gemini blocked prompt: $it" } ?: "No candidates in Gemini response")
            val firstCandidate = candidates.optJSONObject(0)
                ?: throw IOException(blockReason?.let { "Gemini blocked prompt: $it" } ?: "Empty Gemini candidates")
            val finishReason = firstCandidate.optString("finishReason").takeIf { it.isNotBlank() }
            val parts = firstCandidate.optJSONObject("content")?.optJSONArray("parts")
                ?: throw IOException("No content parts in Gemini response${finishReason?.let { " ($it)" } ?: ""}")
            val text = (0 until parts.length())
                .mapNotNull { parts.optJSONObject(it)?.optString("text")?.takeIf { t -> t.isNotBlank() } }
                .joinToString("")
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            if (text.isEmpty()) {
                throw IOException("Empty JSON payload in Gemini response${finishReason?.let { " ($it)" } ?: ""}")
            }

            val parsedJson = JSONObject(text)
            val linesArray = parsedJson.optJSONArray("lines")
                ?: throw IOException("Missing 'lines' array in Gemini JSON")
            return (0 until linesArray.length()).mapNotNull { idx ->
                val item = linesArray.optJSONObject(idx) ?: return@mapNotNull null
                if (!item.has("index")) return@mapNotNull null
                TranslatedLyricLine(
                    index = item.getInt("index"),
                    romanization = item.optString("romanization").trim().takeIf { it.isNotEmpty() },
                    translation = item.optString("translation").trim().takeIf { it.isNotEmpty() }
                )
            }
        }

        internal fun parseGoogleTranslateArrayResponse(responseBody: String): String {
            return parseGoogleTranslateResponseWithLang(responseBody).text
        }

        internal fun parseGoogleTranslateResponseWithLang(responseBody: String): FreeTranslateResult {
            val root = JSONArray(responseBody)
            val segments = root.optJSONArray(0) ?: return FreeTranslateResult("")
            val sb = StringBuilder()
            for (i in 0 until segments.length()) {
                val segment = segments.optJSONArray(i) ?: continue
                val piece = segment.optString(0)
                if (piece.isNotEmpty()) sb.append(piece)
            }
            val detected = root.optString(2).takeIf { it.isNotBlank() && it != "null" }
            return FreeTranslateResult(text = sb.toString(), detectedSourceLang = detected)
        }

        internal fun parseClients5TranslateResponse(responseBody: String): FreeTranslateResult {
            val root = JSONArray(responseBody)
            if (root.length() == 0) return FreeTranslateResult("")
            val first = root.opt(0)
            return when (first) {
                is JSONArray -> {
                    val text = first.optString(0).orEmpty()
                    val detected = first.optString(1).takeIf { it.isNotBlank() && it != "null" }
                    FreeTranslateResult(text = text, detectedSourceLang = detected)
                }
                is String -> FreeTranslateResult(text = first, detectedSourceLang = null)
                else -> FreeTranslateResult("")
            }
        }

        internal fun parseLingvaTranslateResponse(responseBody: String): FreeTranslateResult {
            val root = JSONObject(responseBody)
            val translation = root.optString("translation").orEmpty()
            val detected = root.optJSONObject("info")?.optString("detectedSource")
                ?.takeIf { it.isNotBlank() && it != "null" }
            return FreeTranslateResult(text = translation, detectedSourceLang = detected)
        }

        internal fun classifyScriptBucket(text: String): ScriptBucket {
            val detected = linkedSetOf<ScriptBucket>()
            var hasLatin = false
            var hasKanji = false
            var hasKana = false

            for (ch in text) {
                val code = ch.code
                when {
                    code in 0x3040..0x309F || code in 0x30A0..0x30FF || code in 0x31F0..0x31FF -> {
                        hasKana = true
                    }
                    code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF -> {
                        hasKanji = true
                    }
                    code in 0xAC00..0xD7AF || code in 0x1100..0x11FF || code in 0x3130..0x318F -> {
                        detected.add(ScriptBucket.KOREAN)
                    }
                    code in 0x0400..0x04FF || code in 0x0500..0x052F -> {
                        detected.add(ScriptBucket.CYRILLIC)
                    }
                    code in 0x0600..0x06FF || code in 0x0750..0x077F -> {
                        detected.add(ScriptBucket.ARABIC)
                    }
                    code in 0x0900..0x097F -> {
                        detected.add(ScriptBucket.DEVANAGARI)
                    }
                    code in 0x0E00..0x0E7F -> {
                        detected.add(ScriptBucket.THAI)
                    }
                    code in 0x0370..0x03FF -> {
                        detected.add(ScriptBucket.GREEK)
                    }
                    ch.isLetter() && isLatinChar(ch) -> {
                        hasLatin = true
                    }
                }
            }

            if (hasKana) {
                detected.add(ScriptBucket.JAPANESE)
            } else if (hasKanji) {
                detected.add(ScriptBucket.CHINESE)
            }
            if (hasLatin) {
                detected.add(ScriptBucket.LATIN)
            }

            return when (detected.size) {
                0 -> ScriptBucket.OTHER
                1 -> detected.first()
                else -> ScriptBucket.MIXED
            }
        }

        internal fun splitIntoScriptSegments(text: String): List<ScriptSegment> {
            if (text.isEmpty()) return emptyList()
            val segments = mutableListOf<ScriptSegment>()
            val current = StringBuilder()
            var currentBucket: ScriptBucket? = null

            fun flush() {
                if (current.isNotEmpty() && currentBucket != null) {
                    val segText = current.toString()
                    segments.add(
                        ScriptSegment(
                            text = segText,
                            bucket = currentBucket!!,
                            isTranslatable = currentBucket != ScriptBucket.OTHER && segText.any { it.isLetter() }
                        )
                    )
                    current.clear()
                }
            }

            for (i in text.indices) {
                val ch = text[i]
                val prev = text.getOrNull(i - 1)
                val next = text.getOrNull(i + 1)
                val bucket = when {
                    ch.isWhitespace() || isConnectorPunctuation(ch) -> {
                        // Keep spaces, apostrophes, and hyphens attached to an ongoing translatable phrase
                        // when followed by a character of the same translatable script (or whitespace + same script).
                        val lookahead = text.drop(i + 1).firstOrNull { !it.isWhitespace() }
                        val lookaheadBucket = lookahead?.let { charScriptBucket(it) }
                        if (currentBucket != null && currentBucket != ScriptBucket.OTHER &&
                            lookaheadBucket == currentBucket &&
                            (prev != null && (prev.isLetter() || prev.isWhitespace() || isConnectorPunctuation(prev)))
                        ) {
                            currentBucket!!
                        } else {
                            ScriptBucket.OTHER
                        }
                    }
                    ch.isDigit() -> {
                        if (currentBucket == ScriptBucket.LATIN && next != null && isLatinChar(next)) {
                            ScriptBucket.LATIN
                        } else {
                            ScriptBucket.OTHER
                        }
                    }
                    else -> charScriptBucket(ch)
                }

                if (currentBucket != null && bucket != currentBucket) {
                    flush()
                }
                currentBucket = bucket
                current.append(ch)
            }
            flush()
            return segments
        }

        internal fun splitByClauseDelimiters(text: String): List<ScriptSegment> {
            val parts = mutableListOf<ScriptSegment>()
            var lastIndex = 0
            for (match in CLAUSE_DELIMITER_REGEX.findAll(text)) {
                if (match.range.first > lastIndex) {
                    val chunk = text.substring(lastIndex, match.range.first)
                    parts.add(
                        ScriptSegment(
                            text = chunk,
                            bucket = ScriptBucket.LATIN,
                            isTranslatable = hasTranslatableWords(chunk)
                        )
                    )
                }
                parts.add(
                    ScriptSegment(
                        text = match.value,
                        bucket = ScriptBucket.OTHER,
                        isTranslatable = false
                    )
                )
                lastIndex = match.range.last + 1
            }
            if (lastIndex < text.length) {
                val tail = text.substring(lastIndex)
                parts.add(
                    ScriptSegment(
                        text = tail,
                        bucket = ScriptBucket.LATIN,
                        isTranslatable = hasTranslatableWords(tail)
                    )
                )
            }
            return parts
        }

        internal fun splitAtMiddleWordBoundary(text: String): Pair<String, String>? {
            val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.count { it.any { ch -> ch.isLetter() } } < 4 || words.size < 4) return null
            val mid = words.size / 2
            val left = words.subList(0, mid).joinToString(" ").trim()
            val right = words.subList(mid, words.size).joinToString(" ").trim()
            return if (left.isNotEmpty() && right.isNotEmpty()) left to right else null
        }

        internal fun romanizeMixedAware(
            text: String,
            entireLyricsHasKana: Boolean,
            targetLanguageCode: String
        ): String? {
            if (!MultiLangRomanizer.isScriptThatNeedsRomanization(text)) return null
            val bucket = classifyScriptBucket(text)
            if (bucket != ScriptBucket.MIXED) {
                val skipSemivowelShift = bucket == ScriptBucket.JAPANESE || bucket == ScriptBucket.KOREAN
                return MultiLangRomanizer.romanizeLine(text, entireLyricsHasKana)?.let {
                    MultiLangRomanizer.adaptRomanizationForTargetLanguage(
                        romanized = it,
                        targetLanguageCode = targetLanguageCode,
                        skipSemivowelShift = skipSemivowelShift
                    )
                }
            }
            val segments = splitIntoScriptSegments(text)
            val rebuilt = StringBuilder()
            for (segment in segments) {
                if (!segment.isTranslatable || segment.bucket == ScriptBucket.LATIN || segment.bucket == ScriptBucket.OTHER) {
                    val segText = segment.text
                    val segTrimmedStart = segText.trimStart()
                    if (segText.firstOrNull()?.isWhitespace() != true &&
                        rebuilt.isNotEmpty() &&
                        !rebuilt.last().isWhitespace() &&
                        rebuilt.last().isLetterOrDigit() &&
                        segTrimmedStart.firstOrNull()?.isLetterOrDigit() == true
                    ) {
                        rebuilt.append(' ')
                    }
                    rebuilt.append(segText)
                } else {
                    val skipSemivowelShift = segment.bucket == ScriptBucket.JAPANESE || segment.bucket == ScriptBucket.KOREAN
                    val rawRom = MultiLangRomanizer.romanizeLine(segment.text, entireLyricsHasKana)?.let {
                        MultiLangRomanizer.adaptRomanizationForTargetLanguage(
                            romanized = it,
                            targetLanguageCode = targetLanguageCode,
                            skipSemivowelShift = skipSemivowelShift
                        )
                    } ?: segment.text
                    val normalizedRom = if (rebuilt.any { it.isLetter() }) {
                        rawRom.replaceFirstChar { ch ->
                            if (ch.isUpperCase()) ch.lowercase(Locale.ROOT) else ch.toString()
                        }
                    } else {
                        rawRom
                    }
                    if (rebuilt.isNotEmpty() &&
                        !rebuilt.last().isWhitespace() &&
                        rebuilt.last().isLetterOrDigit() &&
                        normalizedRom.firstOrNull()?.isLetterOrDigit() == true
                    ) {
                        rebuilt.append(' ')
                    }
                    rebuilt.append(normalizedRom)
                }
            }
            return rebuilt.toString().replace(Regex(" {2,}"), " ").trim().takeIf { it.isNotEmpty() }
        }

        private fun hasVerbatimUntranslatedLatinPhrase(
            original: String,
            translated: String,
            targetLanguageCode: String
        ): Boolean {
            return splitIntoScriptSegments(original).any { seg ->
                if (!seg.isTranslatable || seg.bucket != ScriptBucket.LATIN) return@any false
                val phrase = seg.text.trim()
                if (!phrase.contains(' ') || isSegmentAlreadyInTargetLanguage(phrase, targetLanguageCode)) {
                    return@any false
                }
                Regex("(?:^|[^\\p{L}\\p{N}])${Regex.escape(phrase)}(?:$|[^\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
                    .containsMatchIn(translated)
            }
        }

        private fun normalizeTranslationSentenceStart(translated: String, original: String): String {
            val trimmed = translated.trim()
            if (trimmed.isEmpty()) return trimmed
            val firstOrigLetter = original.firstOrNull { it.isLetter() }
            val shouldCapitalize = firstOrigLetter == null ||
                !isLatinChar(firstOrigLetter) ||
                firstOrigLetter.isUpperCase()
            return if (shouldCapitalize && trimmed[0].isLowerCase()) {
                trimmed.replaceFirstChar { it.titlecase(Locale.ROOT) }
            } else {
                trimmed
            }
        }

        private fun charScriptBucket(ch: Char): ScriptBucket {
            val code = ch.code
            return when {
                code in 0x3040..0x309F || code in 0x30A0..0x30FF || code in 0x31F0..0x31FF ||
                    code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF -> ScriptBucket.JAPANESE
                code in 0xAC00..0xD7AF || code in 0x1100..0x11FF || code in 0x3130..0x318F -> ScriptBucket.KOREAN
                code in 0x0400..0x04FF || code in 0x0500..0x052F -> ScriptBucket.CYRILLIC
                code in 0x0600..0x06FF || code in 0x0750..0x077F -> ScriptBucket.ARABIC
                code in 0x0900..0x097F -> ScriptBucket.DEVANAGARI
                code in 0x0E00..0x0E7F -> ScriptBucket.THAI
                code in 0x0370..0x03FF -> ScriptBucket.GREEK
                ch.isLetter() && isLatinChar(ch) -> ScriptBucket.LATIN
                else -> ScriptBucket.OTHER
            }
        }

        private fun isLatinChar(ch: Char): Boolean {
            val block = Character.UnicodeBlock.of(ch)
            return block == Character.UnicodeBlock.BASIC_LATIN ||
                block == Character.UnicodeBlock.LATIN_1_SUPPLEMENT ||
                block == Character.UnicodeBlock.LATIN_EXTENDED_A ||
                block == Character.UnicodeBlock.LATIN_EXTENDED_B ||
                block == Character.UnicodeBlock.LATIN_EXTENDED_ADDITIONAL
        }

        private fun isConnectorPunctuation(ch: Char): Boolean =
            ch == '\'' || ch == '’' || ch == '-'

        private fun hasTranslatableWords(text: String): Boolean {
            val lettersOnly = text.filter { it.isLetter() }
            if (lettersOnly.length < 2) return false
            val lower = text.trim().lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\s]"), "").trim()
            if (lower.isEmpty()) return false
            return lower !in NON_LEXICAL_VOCABLES
        }

        private fun isEffectivelyUnchanged(original: String, candidate: String): Boolean {
            val normOrig = original.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")
            val normCand = candidate.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")
            return normOrig.isNotEmpty() && normOrig == normCand
        }

        private fun containsUntranslatedForeignScript(text: String, targetLanguageCode: String): Boolean {
            val baseLang = normalizeBaseLanguage(targetLanguageCode)
            val latinTarget = baseLang !in setOf("ja", "ko", "zh", "ru", "uk", "bg", "sr", "be", "mk", "ar", "hi", "pa", "th", "el")
            if (!latinTarget) return false
            return text.any { ch ->
                val code = ch.code
                code in 0x3040..0x309F ||
                    code in 0x30A0..0x30FF ||
                    code in 0x4E00..0x9FFF ||
                    code in 0xAC00..0xD7AF ||
                    code in 0x0400..0x04FF ||
                    code in 0x0600..0x06FF ||
                    code in 0x0900..0x097F ||
                    code in 0x0E00..0x0E7F ||
                    code in 0x0370..0x03FF
            }
        }

        private fun normalizeBaseLanguage(code: String): String =
            code.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')

        private fun chunkByCountAndChars(
            items: List<Pair<Int, String>>,
            maxCount: Int,
            maxChars: Int
        ): List<List<Pair<Int, String>>> {
            val batches = mutableListOf<List<Pair<Int, String>>>()
            var current = mutableListOf<Pair<Int, String>>()
            var currentChars = 0

            for (item in items) {
                val len = item.second.length
                if (current.isNotEmpty() && (current.size >= maxCount || currentChars + len > maxChars)) {
                    batches.add(current)
                    current = mutableListOf()
                    currentChars = 0
                }
                current.add(item)
                currentChars += len + 1
            }
            if (current.isNotEmpty()) {
                batches.add(current)
            }
            return batches
        }

        private fun parseRetryAfterMs(headerValue: String?): Long? {
            val seconds = headerValue?.trim()?.toLongOrNull() ?: return null
            return (seconds * 1000L).coerceIn(500L, MAX_RETRY_WAIT_MS)
        }

        private fun summarizeGeminiFailure(error: Exception): String {
            val msg = error.message.orEmpty()
            return when {
                "429" in msg || "RESOURCE_EXHAUSTED" in msg -> "HTTP 429 (límite de cuota)"
                "401" in msg || "403" in msg || "API_KEY_INVALID" in msg -> "Clave API inválida"
                else -> msg.take(80).ifBlank { "Error de API" }
            }
        }

        internal fun applyTranslationsToLyrics(
            lyrics: Lyrics,
            translated: Map<Int, TranslatedLyricLine>,
            entireLyricsHasKana: Boolean,
            targetLanguageCode: String = "en"
        ): Lyrics {
            val synced = lyrics.synced
            if (!synced.isNullOrEmpty()) {
                val updatedSynced = synced.mapIndexed { index, line ->
                    val entry = translated[index]
                    val alreadyTargetScript = isSegmentAlreadyInTargetLanguage(
                        line.line,
                        targetLanguageCode,
                        entireLyricsHasKana
                    )
                    val fallbackRomanization = if (
                        !alreadyTargetScript &&
                        entry?.romanization.isNullOrBlank() &&
                        line.romanization.isNullOrBlank() &&
                        MultiLangRomanizer.isScriptThatNeedsRomanization(line.line)
                    ) {
                        romanizeMixedAware(line.line, entireLyricsHasKana, targetLanguageCode)
                    } else null

                    val resolvedTranslation = normalizeReturnedTranslation(
                        originalLine = line.line,
                        candidate = entry?.translation ?: line.translation
                    )

                    line.copy(
                        romanization = entry?.romanization ?: line.romanization ?: fallbackRomanization,
                        translation = resolvedTranslation
                    )
                }
                return backfillPlainFromSynced(lyrics.copy(synced = updatedSynced))
            }

            val plain = lyrics.plain
            if (!plain.isNullOrEmpty()) {
                val translationsList = plain.mapIndexed { index, raw ->
                    val primary = raw.lineSequence().firstOrNull()?.trim().orEmpty()
                    if (primary.isEmpty()) null else {
                        normalizeReturnedTranslation(primary, translated[index]?.translation)
                    }
                }
                val romanizationsList = plain.mapIndexed { index, raw ->
                    val primary = raw.lineSequence().firstOrNull()?.trim().orEmpty()
                    val alreadyTargetScript = primary.isNotEmpty() && isSegmentAlreadyInTargetLanguage(
                        primary,
                        targetLanguageCode,
                        entireLyricsHasKana
                    )
                    if (primary.isEmpty()) {
                        null
                    } else {
                        translated[index]?.romanization ?: if (!alreadyTargetScript) {
                            romanizeMixedAware(primary, entireLyricsHasKana, targetLanguageCode)
                        } else {
                            null
                        }
                    }
                }
                return lyrics.copy(
                    plainTranslations = translationsList,
                    plainRomanizations = romanizationsList
                )
            }

            return lyrics
        }

        private fun normalizeReturnedTranslation(originalLine: String, candidate: String?): String? {
            val trimmed = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return if (isEffectivelyUnchanged(originalLine, trimmed)) null else trimmed
        }

        internal fun backfillPlainFromSynced(lyrics: Lyrics): Lyrics {
            val synced = lyrics.synced
            val plain = lyrics.plain
            if (synced.isNullOrEmpty() || plain.isNullOrEmpty()) return lyrics

            val queues = HashMap<String, ArrayDeque<SyncedLine>>(synced.size)
            val fallbackByText = HashMap<String, SyncedLine>(synced.size)
            synced.forEach { line ->
                val key = line.line.trim()
                if (key.isNotEmpty()) {
                    queues.getOrPut(key) { ArrayDeque() }.addLast(line)
                    fallbackByText.putIfAbsent(key, line)
                }
            }

            val existingTranslations = lyrics.plainTranslations
            val existingRomanizations = lyrics.plainRomanizations
            val translationsList = ArrayList<String?>(plain.size)
            val romanizationsList = ArrayList<String?>(plain.size)

            plain.forEachIndexed { index, raw ->
                val primary = raw.lineSequence().firstOrNull()?.trim().orEmpty()
                if (primary.isEmpty()) {
                    translationsList.add(null)
                    romanizationsList.add(null)
                } else {
                    val matched = queues[primary]?.removeFirstOrNull() ?: fallbackByText[primary]
                    translationsList.add(matched?.translation ?: existingTranslations?.getOrNull(index))
                    romanizationsList.add(matched?.romanization ?: existingRomanizations?.getOrNull(index))
                }
            }

            return lyrics.copy(
                plainTranslations = translationsList,
                plainRomanizations = romanizationsList
            )
        }

        private fun extractGeminiErrorMessage(body: String): String? = runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        }.getOrNull()

        fun stripTranslations(lyrics: Lyrics): Lyrics {
            val strippedSynced = lyrics.synced?.map { it.copy(translation = null, romanization = null) }
            val strippedPlain = if (strippedSynced != null) {
                lyrics.plain?.map { it.lineSequence().firstOrNull().orEmpty() }
            } else {
                lyrics.plain
            }
            return lyrics.copy(
                synced = strippedSynced,
                plain = strippedPlain,
                plainTranslations = null,
                plainRomanizations = null
            )
        }

        private data class CachedLineTranslation(
            val translation: String?,
            val romanization: String?
        )

        private val COLLAPSE_WHITESPACE_REGEX = Regex("""\s+""")

        private fun normalizeLineForCacheMatch(line: String): String =
            line.trim().replace(COLLAPSE_WHITESPACE_REGEX, " ").lowercase(Locale.ROOT)

        internal fun extractNormalizedLineTexts(lyrics: Lyrics): List<String> =
            extractTranslatableLines(lyrics)
                .map { (_, text) -> normalizeLineForCacheMatch(text) }
                .filter { it.isNotEmpty() }

        internal fun normalizedTextHash(lyrics: Lyrics): String {
            val lines = extractNormalizedLineTexts(lyrics)
            if (lines.isEmpty()) return ""
            val raw = lines.joinToString("\n")
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        internal fun reprojectCachedTranslations(cached: Lyrics, targetLyrics: Lyrics): Lyrics? {
            val hasCachedTranslation = cached.synced?.any { !it.translation.isNullOrBlank() } == true ||
                cached.plainTranslations?.any { !it.isNullOrBlank() } == true
            if (!hasCachedTranslation) return null

            val queues = HashMap<String, ArrayDeque<CachedLineTranslation>>()
            val fallbackByKey = HashMap<String, CachedLineTranslation>()

            fun recordEntry(rawText: String, translation: String?, romanization: String?) {
                val key = normalizeLineForCacheMatch(rawText)
                if (key.isEmpty()) return
                val entry = CachedLineTranslation(
                    translation = translation?.takeIf { it.isNotBlank() },
                    romanization = romanization?.takeIf { it.isNotBlank() }
                )
                queues.getOrPut(key) { ArrayDeque() }.addLast(entry)
                if (entry.translation != null || entry.romanization != null) {
                    fallbackByKey.putIfAbsent(key, entry)
                }
            }

            val cachedSynced = cached.synced
            if (!cachedSynced.isNullOrEmpty()) {
                cachedSynced.forEach { line ->
                    recordEntry(line.line, line.translation, line.romanization)
                }
            } else {
                val cachedPlain = cached.plain.orEmpty()
                cachedPlain.forEachIndexed { idx, raw ->
                    val primary = raw.lineSequence().firstOrNull().orEmpty()
                    recordEntry(
                        rawText = primary,
                        translation = cached.plainTranslations?.getOrNull(idx),
                        romanization = cached.plainRomanizations?.getOrNull(idx)
                    )
                }
            }

            if (queues.isEmpty()) return null

            val targetSynced = targetLyrics.synced
            if (!targetSynced.isNullOrEmpty()) {
                val updatedSynced = targetSynced.map { line ->
                    val key = normalizeLineForCacheMatch(line.line)
                    if (key.isEmpty()) {
                        line
                    } else {
                        val matched = queues[key]?.removeFirstOrNull() ?: fallbackByKey[key]
                        line.copy(
                            translation = matched?.translation ?: line.translation,
                            romanization = matched?.romanization ?: line.romanization
                        )
                    }
                }
                if (updatedSynced.none { !it.translation.isNullOrBlank() }) return null
                return backfillPlainFromSynced(targetLyrics.copy(synced = updatedSynced))
            }

            val targetPlain = targetLyrics.plain
            if (!targetPlain.isNullOrEmpty()) {
                val translations = ArrayList<String?>(targetPlain.size)
                val romanizations = ArrayList<String?>(targetPlain.size)
                targetPlain.forEachIndexed { idx, raw ->
                    val primary = raw.lineSequence().firstOrNull().orEmpty()
                    val key = normalizeLineForCacheMatch(primary)
                    if (key.isEmpty()) {
                        translations.add(null)
                        romanizations.add(null)
                    } else {
                        val matched = queues[key]?.removeFirstOrNull() ?: fallbackByKey[key]
                        translations.add(matched?.translation ?: targetLyrics.plainTranslations?.getOrNull(idx))
                        romanizations.add(matched?.romanization ?: targetLyrics.plainRomanizations?.getOrNull(idx))
                    }
                }
                if (translations.none { !it.isNullOrBlank() }) return null
                return targetLyrics.copy(
                    plainTranslations = translations,
                    plainRomanizations = romanizations
                )
            }

            return null
        }

        fun contentHash(lyrics: Lyrics): String {
            val raw = buildString {
                lyrics.synced?.forEach { append(it.time).append(':').append(it.line.trim()).append('\n') }
                lyrics.plain?.forEach { append(it.trim()).append('\n') }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        private fun fingerprintLyrics(
            lyrics: Lyrics,
            useGemini: Boolean,
            geminiModel: String = DEFAULT_GEMINI_MODEL
        ): String {
            val raw = buildString {
                if (useGemini) {
                    append("g5:").append(sanitizeModelId(geminiModel)).append(':')
                } else {
                    append("f5:")
                }
                lyrics.synced?.forEach { append(it.time).append(':').append(it.line).append('\n') }
                lyrics.plain?.forEach { append(it).append('\n') }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }

        private fun safeFilePart(value: String): String =
            value.replace(Regex("""[^A-Za-z0-9._-]"""), "_")

        private val NON_LEXICAL_VOCABLES = setOf(
            "oh", "ooh", "oooh", "ah", "aah", "aaah", "uh", "eh", "hm", "hmm", "mhm",
            "la", "la la", "la la la", "na", "na na", "na na na", "da", "da da",
            "woah", "whoa", "yeah", "yea", "ay", "ayy", "ey", "hey", "ha", "haha"
        )

        private val WORD_TOKEN_REGEX = Regex("""[\p{L}']+""")
        private val FRENCH_APOSTROPHE_REGEX = Regex("""\b(?:j|qu|n)'\p{L}{2,}""")
        private val ITALIAN_APOSTROPHE_REGEX = Regex("""\b(?:c'è|c'era|c'erano|dell'\p{L}+|nell'\p{L}+|all'\p{L}+|sull'\p{L}+|dall'\p{L}+|un'\p{L}+)""")
        private val NON_RUSSIAN_CYRILLIC_CHARS = setOf('і', 'ї', 'є', 'ґ', 'ў', 'ђ', 'ћ', 'џ', 'љ', 'њ', 'ј', 'І', 'Ї', 'Є', 'Ґ', 'Ў', 'Ђ', 'Ћ', 'Џ', 'Љ', 'Њ', 'Ј')

        internal val LATIN_EXCLUSIVE_TOKENS: Map<String, Set<String>> = mapOf(
            "es" to setOf(
                "el", "él", "los", "las", "ellos", "ellas", "nosotros", "nosotras", "ustedes",
                "vosotros", "tú", "mí", "conmigo", "hacia", "hasta", "desde", "según", "pero",
                "sino", "aunque", "mientras", "cuando", "cuándo", "donde", "dónde", "quien",
                "quién", "quienes", "cómo", "cuál", "cuáles", "cuánto", "cuánta", "cuántos",
                "cuántas", "qué", "además", "entonces", "luego", "ahora", "después", "todavía",
                "siempre", "jamás", "también", "tampoco", "sólo", "solamente", "muy", "mucho",
                "mucha", "muchos", "muchas", "pocos", "pocas", "nadie",
                "alguien", "ningún", "ninguno", "ninguna", "algún", "alguno", "alguna", "otro",
                "otra", "otros", "otras", "mismo", "misma", "aquí", "ahí", "allí", "allá",
                "acá", "cerca", "lejos", "hoy", "ayer", "mañana", "noche", "noches", "día",
                "días", "tarde", "vez", "veces", "más", "peor", "bueno", "buena", "así", "sí",
                "estos", "estas", "esos", "esas", "eso", "esto", "aquel", "aquella", "aquellos",
                "aquellas", "mío", "mía", "tuyo", "tuya", "suyo", "suya", "nuestro", "nuestra",
                "vuestro", "vuestra", "delante", "detrás", "encima", "debajo", "fuera", "eres",
                "fueron", "fuimos", "fue", "estoy", "están", "tengo", "tienes", "tiene",
                "tenemos", "tienen", "tenía", "tuve", "tuvo", "quiero", "quieres", "quiere",
                "quieren", "quise", "quiso", "puedo", "puedes", "puede", "pueden", "pude",
                "pudo", "sabes", "saben", "sé", "siento", "sientes", "sienten", "dices",
                "decimos", "dicen", "dime", "dame", "dile", "hazme", "mira", "mírame", "veo",
                "ves", "vienen", "voy", "iba", "ibas", "hago", "haces", "hace", "hacemos",
                "hacen", "hice", "hizo", "extraño", "pienso", "piensas", "piensa", "sueño",
                "sueños", "lloro", "lloras", "llora", "baila", "bailando", "bailar", "soñando",
                "llorando", "caminando", "sintiendo", "viviendo", "muriendo", "cayendo",
                "volando", "corazón", "corazones", "cielos", "tierra", "fuego", "viento",
                "lluvia", "estrella", "estrellas", "ojos", "labios", "manos", "piel", "sangre",
                "cuerpo", "beso", "besos", "abrazo", "abrazos", "dolor", "miedo", "ganas",
                "suerte", "tiempo", "verdad", "silencio", "ruido", "canción", "historia",
                "camino", "puerta", "ventana", "calle", "ciudad", "mujer", "mujeres", "hombre",
                "hombres", "niña", "niño", "chica", "chico", "amiga", "amigas", "hermano",
                "hermana", "bebé", "loco", "loca", "bonita", "bonito", "hermosa", "hermoso",
                "nuevo", "nueva", "viejo", "vieja", "pequeño", "pequeña", "negro", "negra",
                "blanco", "blanca", "rojo", "roja", "dios", "oye", "ven"
            ),
            "en" to setOf(
                "i'm", "you're", "we're", "they're", "he's", "she's", "it's", "that's",
                "there's", "here's", "what's", "who's", "where's", "how's", "i've", "you've",
                "we've", "they've", "i'll", "you'll", "we'll", "they'll", "he'll", "she'll",
                "it'll", "i'd", "you'd", "we'd", "they'd", "he'd", "she'd", "don't", "doesn't",
                "didn't", "won't", "wouldn't", "can't", "couldn't", "shouldn't", "isn't",
                "aren't", "wasn't", "weren't", "haven't", "hasn't", "hadn't", "ain't", "let's",
                "gonna", "wanna", "gotta", "lemme", "gimme", "y'all", "the", "and", "you",
                "your", "yours", "yourself", "my", "myself", "our", "ours", "their", "theirs",
                "his", "hers", "herself", "its", "they", "them", "she", "him", "himself",
                "this", "that", "these", "those", "what", "which", "who", "whom", "whose",
                "where", "when", "why", "how", "with", "without", "from", "into", "onto",
                "upon", "about", "above", "below", "under", "over", "through", "between",
                "among", "before", "after", "during", "until", "while", "because", "since",
                "though", "although", "unless", "whether", "if", "but", "yet", "just", "only",
                "still", "already", "never", "always", "ever", "often", "sometimes", "maybe",
                "perhaps", "really", "truly", "very", "much", "more", "most", "some", "any",
                "every", "each", "both", "nothing", "everything", "something", "anything",
                "nobody", "everybody", "somebody", "anybody", "someone", "everyone", "anyone",
                "now", "then", "here", "there", "away", "back", "down", "out", "off", "again",
                "too", "even", "almost", "enough", "right", "left", "are", "were", "been",
                "being", "have", "has", "had", "having", "does", "did", "doing", "done",
                "would", "could", "should", "shall", "might", "must", "can", "cannot", "need",
                "want", "know", "knew", "known", "think", "thought", "feel", "felt", "love",
                "hate", "miss", "like", "look", "looking", "see", "saw", "seen", "hear",
                "heard", "say", "said", "tell", "told", "ask", "asked", "make", "made", "take",
                "took", "taken", "give", "gave", "given", "keep", "kept", "leave", "hold",
                "held", "fall", "fell", "break", "broke", "broken", "stand", "stay", "wait",
                "waiting", "walk", "run", "running", "cry", "crying", "smile", "laugh",
                "dream", "dreaming", "sleep", "wake", "live", "living", "dying", "remember",
                "forget", "believe", "trust", "try", "trying", "lose", "lost", "find",
                "found", "heart", "soul", "mind", "eyes", "lips", "hands", "face", "head",
                "body", "blood", "tears", "pain", "fear", "hope", "life", "world", "time",
                "night", "tonight", "today", "tomorrow", "yesterday", "morning", "forever",
                "alone", "together", "girl", "boy", "woman", "friend", "friends", "home",
                "house", "road", "street", "sky", "rain", "fire", "water", "light", "dark",
                "shadow", "song", "music", "words", "voice", "kiss", "touch", "good", "bad",
                "better", "best", "worst", "true", "wrong", "cold", "sweet", "high", "deep",
                "little", "small", "new", "old", "young", "first", "last", "please", "sorry",
                "thanks", "thank", "hello", "goodbye", "bye", "is", "it", "we", "he", "for",
                "of", "yes", "sunshine"
            ),
            "pt" to setOf(
                "eu", "você", "vocês", "nós", "eles", "elas", "não", "meu", "minha", "meus",
                "minhas", "teu", "teus", "tuas", "seu", "seus", "nosso", "nossa", "nossos",
                "nossas", "isso", "isto", "aquilo", "esse", "essa", "esses", "essas", "aquele",
                "aquela", "aqueles", "aquelas", "aí", "ali", "lá", "cá", "então", "agora",
                "depois", "hoje", "ontem", "amanhã", "noite", "manhã", "ninguém", "alguém",
                "tudo", "muito", "muita", "muitos", "muitas", "pouco", "pouca", "poucos",
                "poucas", "também", "ainda", "já", "só", "embora", "enquanto", "onde", "quem",
                "comigo", "com", "sem", "pra", "pros", "pras", "estou", "estão", "sou", "és",
                "são", "foi", "foram", "tenho", "tens", "tem", "temos", "têm", "tinha", "tive",
                "teve", "quero", "quer", "querem", "pode", "podem", "sabem", "sinto", "sentem",
                "diz", "dizem", "vejo", "vê", "vem", "vêm", "vou", "vão", "faço", "faz",
                "fazem", "saudade", "saudades", "coração", "corações", "beijo", "beijos",
                "abraço", "olhos", "mãos", "lábios", "medo", "sonho", "sonhos", "chuva", "céu",
                "céus", "chão", "estrela", "estrelas", "canção", "mulher", "homem", "menina",
                "menino", "garota", "garoto", "paixão", "solidão", "ilusão", "razão",
                "verdade", "felicidade", "demais", "assim", "mesmo", "mesma", "outro", "outra",
                "outros", "outras", "jeito", "coisa", "coisas", "irmão", "irmã", "deus", "olhar"
            ),
            "fr" to setOf(
                "je", "nous", "vous", "ils", "elles", "moi", "toi", "eux", "mon", "mes", "tes",
                "ses", "notre", "votre", "leurs", "ce", "cet", "cette", "ces", "celui", "celle",
                "ceux", "celles", "ceci", "cela", "ça", "qui", "quoi", "quel", "quelle", "quels",
                "quelles", "où", "quand", "comment", "pourquoi", "combien", "avec", "dans",
                "vers", "chez", "contre", "depuis", "pendant", "avant", "après", "toujours",
                "souvent", "parfois", "encore", "déjà", "aussi", "très", "trop", "peu",
                "beaucoup", "tout", "tous", "toute", "toutes", "rien", "personne", "quelque",
                "quelques", "aucun", "aucune", "autre", "autres", "même", "mêmes", "maintenant",
                "aujourd'hui", "hier", "demain", "nuit", "jour", "jours", "soir", "matin",
                "fois", "suis", "sommes", "êtes", "sont", "étais", "était", "étaient", "avons",
                "avez", "ont", "avais", "avait", "avaient", "veux", "veut", "voulons",
                "voulez", "veulent", "peux", "peut", "pouvons", "pouvez", "peuvent", "sais",
                "sait", "savons", "savez", "savent", "vais", "allons", "allez", "vont", "fais",
                "fait", "faisons", "faites", "font", "dit", "disons", "dite", "disent", "vois",
                "voit", "voyons", "voyez", "voient", "viens", "vient", "venons", "venez",
                "viennent", "aime", "aimes", "aimons", "aimez", "aiment", "amour", "cœur",
                "coeur", "yeux", "lèvres", "mains", "larmes", "douleur", "peine", "peur",
                "rêve", "rêves", "vie", "monde", "ciel", "soleil", "lune", "étoile", "étoiles",
                "pluie", "chanson", "musique", "mots", "voix", "baiser", "baisers", "femme",
                "homme", "fille", "garçon", "amis", "amie", "beau", "beaux",
                "belles", "bonheur", "malheur", "tristesse", "lumière", "ombre", "seul",
                "seule", "vrai", "faux", "fou", "folle", "doux", "douce", "oui", "merci",
                "bonjour", "bonsoir", "adieu", "parce", "et"
            ),
            "de" to setOf(
                "ich", "er", "wir", "ihr", "sie", "mich", "dich", "sich", "uns", "euch", "ihm",
                "ihn", "ihnen", "mein", "meine", "meinen", "meiner", "meines", "dein", "deine",
                "deinen", "deiner", "deines", "sein", "seine", "seinen", "unser", "unsere",
                "euer", "eure", "der", "das", "dem", "ein", "eine", "einen", "einem", "einer",
                "eines", "kein", "keine", "keinen", "keinem", "keiner", "und", "oder", "aber",
                "denn", "weil", "wenn", "wann", "warum", "wieso", "wohin", "woher", "wie",
                "wer", "wen", "wem", "wessen", "nicht", "nichts", "nie", "niemals", "immer",
                "schon", "noch", "auch", "nur", "sehr", "viel", "viele", "alles", "alle",
                "etwas", "jemand", "niemand", "jetzt", "heute", "gestern", "morgen", "nacht",
                "nächte", "tage", "zeit", "hier", "dort", "zurück", "wieder", "zusammen",
                "allein", "mit", "ohne", "für", "gegen", "durch", "über", "unter", "auf", "aus",
                "bei", "nach", "von", "vor", "zu", "zum", "zur", "bis", "seit", "zwischen",
                "bist", "ist", "sind", "seid", "waren", "habe", "hast", "haben", "habt",
                "hatte", "hatten", "werde", "wirst", "wird", "werden", "werdet", "wurde",
                "wurden", "kann", "kannst", "können", "könnt", "muss", "musst", "müssen",
                "willst", "wollen", "wollt", "soll", "sollst", "sollen", "mögen", "möchte",
                "weißt", "weiß", "wissen", "fühle", "fühlst", "fühlt", "liebe", "liebst",
                "liebt", "glaube", "glaubst", "denke", "denkst", "sehe", "siehst", "sieht",
                "höre", "hörst", "sage", "sagst", "sagt", "gehe", "gehst", "geht", "komme",
                "kommst", "kommt", "bleibe", "bleibst", "bleibt", "herz", "herzen", "seele",
                "augen", "lippen", "hände", "tränen", "schmerz", "angst", "hoffnung", "leben",
                "welt", "himmel", "erde", "sonne", "mond", "sterne", "regen", "feuer",
                "wasser", "licht", "schatten", "dunkel", "musik", "lied", "lieder", "worte",
                "stimme", "kuss", "küsse", "frau", "mädchen", "junge", "freund", "freunde",
                "schön", "schöne", "wahr", "falsch", "kalt", "tief", "hoch", "neu", "groß",
                "klein", "glück", "glücklich", "traurig", "einsam", "danke", "bitte", "nein",
                "gute", "guten"
            ),
            "it" to setOf(
                "io", "lei", "noi", "voi", "loro", "mio", "mia", "miei", "mie", "tuo", "tuoi",
                "tue", "suo", "suoi", "sue", "nostro", "nostra", "nostri", "nostre", "vostro",
                "vostra", "vostri", "vostre", "gli", "che", "chi", "cui", "perché",
                "però", "quindi", "allora", "così", "qui", "qua", "lì", "adesso", "oggi",
                "ieri", "domani", "ancora", "già", "molto", "molti", "molte", "pochi",
                "poche", "troppo", "troppi", "troppe", "tutto", "tutti", "tutta", "tutte",
                "niente", "nulla", "nessuno", "nessuna", "qualcuno", "qualcosa", "ogni",
                "altro", "altra", "altri", "altre", "stesso", "stessa", "senza", "verso",
                "contro", "sopra", "sotto", "dentro", "fuori", "prima", "dopo", "mentre",
                "finchè", "finché", "anche", "neanche", "nemmeno", "soltanto",
                "insieme", "sono", "siamo", "erano", "stato", "stata", "abbiamo", "avete",
                "hanno", "avevo", "aveva", "voglio", "vuoi", "vuole", "vogliamo", "vogliono",
                "puoi", "può", "possiamo", "possono", "sai", "sappiamo", "sanno", "sento",
                "senti", "sentiamo", "sentono", "dici", "diciamo", "dicono", "vedi", "vede",
                "vediamo", "vedono", "vengo", "vieni", "veniamo", "vengono", "vado",
                "andiamo", "vanno", "faccio", "facciamo", "fanno", "amiamo", "amano",
                "amore", "cuore", "anima", "occhi", "labbra", "mani", "lacrime", "dolore",
                "paura", "sogno", "sogni", "vita", "mondo", "cieli", "pioggia", "fuoco",
                "acqua", "luce", "ombra", "canzone", "parole", "voce", "bacio", "baci",
                "notte", "notti", "giorno", "giorni", "mattina", "sera", "volta", "volte",
                "donna", "uomo", "ragazza", "ragazzo", "amico", "amici", "amica", "bello",
                "bella", "belli", "vero", "vera", "felice",
                "nuovo", "nuova", "vecchio", "vecchia", "grazie", "prego", "scusa",
                "buongiorno", "buonasera", "addio", "arrivederci", "forse", "davvero", "più"
            )
        )

        private fun scoreLatinLanguages(text: String): Map<String, Int> {
            val lower = text.lowercase(Locale.ROOT).replace('’', '\'')
            val scores = HashMap<String, Int>(6)

            fun addScore(lang: String, delta: Int) {
                scores[lang] = (scores[lang] ?: 0) + delta
            }

            if (lower.any { it == 'ñ' || it == '¿' || it == '¡' }) addScore("es", 3)
            if (lower.any { it == 'ã' || it == 'õ' }) addScore("pt", 4)
            if (lower.any { it == 'ß' }) addScore("de", 4)
            if (lower.any { it == 'ä' || it == 'ö' } ||
                lower.indices.any { i -> lower[i] == 'ü' && lower.getOrNull(i - 1) != 'g' }
            ) {
                addScore("de", 2)
            }
            if (lower.any { it == 'œ' || it == 'æ' || it == 'ù' || it == 'û' || it == 'î' }) {
                addScore("fr", 3)
            }
            if (lower.any { it == 'ò' || it == 'ì' }) addScore("it", 3)
            if (FRENCH_APOSTROPHE_REGEX.containsMatchIn(lower)) addScore("fr", 3)
            if (ITALIAN_APOSTROPHE_REGEX.containsMatchIn(lower)) addScore("it", 3)

            for (match in WORD_TOKEN_REGEX.findAll(lower)) {
                val token = match.value.trim('\'')
                val rawToken = match.value
                var matched = false
                for ((lang, words) in LATIN_EXCLUSIVE_TOKENS) {
                    if (rawToken in words || (token.isNotEmpty() && token in words)) {
                        addScore(lang, 1)
                        matched = true
                        break
                    }
                }
                if (!matched && token.length >= 5) {
                    when {
                        token.endsWith("ción") || token.endsWith("ciones") ||
                            token.endsWith("sión") || token.endsWith("siones") ||
                            token.endsWith("miento") || token.endsWith("mientos") ||
                            token.endsWith("iendo") || token.endsWith("aron") ||
                            token.endsWith("ieron") -> addScore("es", 2)
                        token.endsWith("ção") || token.endsWith("ções") ||
                            token.endsWith("ões") || token.endsWith("ãos") ||
                            token.endsWith("ães") || token.endsWith("inho") ||
                            token.endsWith("inha") -> addScore("pt", 2)
                        token.endsWith("eaux") || token.endsWith("euse") ||
                            token.endsWith("euses") -> addScore("fr", 2)
                        token.endsWith("heit") || token.endsWith("keit") ||
                            token.endsWith("schaft") -> addScore("de", 2)
                        token.endsWith("zione") || token.endsWith("zioni") ||
                            token.endsWith("aggio") || token.endsWith("ezza") ||
                            token.endsWith("issimo") || token.endsWith("issima") ||
                            token.endsWith("iamo") -> addScore("it", 2)
                    }
                }
            }

            // Tie-breaker for accented Spanish words when no competing Romance signals exist
            if ((scores["es"] ?: 0) >= 1 &&
                (scores["pt"] ?: 0) == 0 &&
                (scores["fr"] ?: 0) == 0 &&
                (scores["it"] ?: 0) == 0 &&
                lower.any { it in "áéíóúÁÉÍÓÚ" }
            ) {
                addScore("es", 1)
            }

            return scores
        }

        private fun hasExclusiveTargetDiacritic(text: String, targetBase: String): Boolean {
            val lower = text.lowercase(Locale.ROOT)
            return when (targetBase) {
                "es" -> lower.any { it == 'ñ' || it == '¿' || it == '¡' }
                "pt" -> lower.any { it == 'ã' || it == 'õ' }
                "de" -> lower.any { it == 'ß' || it == 'ä' || it == 'ö' } ||
                    lower.indices.any { i -> lower[i] == 'ü' && lower.getOrNull(i - 1) != 'g' }
                "fr" -> lower.any { it == 'œ' || it == 'æ' || it == 'ù' || it == 'û' || it == 'î' }
                "it" -> lower.any { it == 'ò' || it == 'ì' }
                else -> false
            }
        }

        private fun isScriptAlreadyInTargetLanguage(
            text: String,
            bucket: ScriptBucket,
            targetLanguageCode: String,
            entireLyricsHasKana: Boolean = false
        ): Boolean {
            val targetBase = normalizeBaseLanguage(targetLanguageCode)
            return when (targetBase) {
                "ja" -> bucket == ScriptBucket.JAPANESE ||
                    (entireLyricsHasKana && bucket == ScriptBucket.CHINESE)
                "ko" -> bucket == ScriptBucket.KOREAN
                "zh" -> bucket == ScriptBucket.CHINESE
                "ru" -> bucket == ScriptBucket.CYRILLIC && text.none { it in NON_RUSSIAN_CYRILLIC_CHARS }
                "ar" -> bucket == ScriptBucket.ARABIC
                "hi" -> bucket == ScriptBucket.DEVANAGARI
                "th" -> bucket == ScriptBucket.THAI
                "el" -> bucket == ScriptBucket.GREEK
                else -> false
            }
        }

        internal fun isSegmentAlreadyInTargetLanguage(
            text: String,
            targetLanguageCode: String,
            entireLyricsHasKana: Boolean = false
        ): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return true
            if (!hasTranslatableWords(trimmed)) return true
            val bucket = classifyScriptBucket(trimmed)
            if (bucket == ScriptBucket.MIXED) return false
            val targetBase = normalizeBaseLanguage(targetLanguageCode)
            if (bucket != ScriptBucket.LATIN) {
                return isScriptAlreadyInTargetLanguage(trimmed, bucket, targetBase, entireLyricsHasKana)
            }
            if (targetBase !in LATIN_EXCLUSIVE_TOKENS) return false
            val scores = scoreLatinLanguages(trimmed)
            val targetScore = scores[targetBase] ?: 0
            val foreignScore = scores.entries.sumOf { (lang, score) -> if (lang != targetBase) score else 0 }
            if (foreignScore > 0) return false
            val wordCount = WORD_TOKEN_REGEX.findAll(trimmed).count()
            return targetScore >= 2 ||
                (targetScore >= 1 && (wordCount <= 5 || hasExclusiveTargetDiacritic(trimmed, targetBase)))
        }

        internal fun isLikelySameLanguageLine(
            text: String,
            targetLanguageCode: String,
            entireLyricsHasKana: Boolean = false
        ): Boolean {
            if (isSegmentAlreadyInTargetLanguage(text, targetLanguageCode, entireLyricsHasKana)) {
                return true
            }
            return false
        }

        internal fun filterLinesNeedingTranslation(
            lines: List<Pair<Int, String>>,
            targetLanguageCode: String,
            entireLyricsHasKana: Boolean = false
        ): LineFilterResult {
            if (lines.isEmpty()) return LineFilterResult(emptyList(), 0)
            val targetBase = normalizeBaseLanguage(targetLanguageCode)
            val isSupportedLatinTarget = targetBase in LATIN_EXCLUSIVE_TOKENS

            var foreignSignalLines = 0
            var explicitTargetLines = 0
            var translatableCount = 0

            data class EvaluatedLine(
                val pair: Pair<Int, String>,
                val translatable: Boolean,
                val bucket: ScriptBucket,
                val targetScore: Int,
                val foreignScore: Int,
                val wordCount: Int
            )

            val evaluated = lines.map { pair ->
                val text = pair.second
                val translatable = hasTranslatableWords(text)
                val bucket = classifyScriptBucket(text)
                if (!translatable) {
                    EvaluatedLine(pair, translatable = false, bucket = bucket, targetScore = 0, foreignScore = 0, wordCount = 0)
                } else {
                    translatableCount++
                    if (bucket != ScriptBucket.LATIN) {
                        val sameScript = bucket != ScriptBucket.MIXED &&
                            isScriptAlreadyInTargetLanguage(text, bucket, targetBase, entireLyricsHasKana)
                        if (sameScript) {
                            explicitTargetLines++
                        } else {
                            foreignSignalLines++
                        }
                        EvaluatedLine(pair, translatable = true, bucket = bucket, targetScore = if (sameScript) 2 else 0, foreignScore = if (sameScript) 0 else 2, wordCount = 0)
                    } else if (!isSupportedLatinTarget) {
                        // Target uses non-Latin script or unlisted Latin language -> Latin line needs translation.
                        foreignSignalLines++
                        EvaluatedLine(pair, translatable = true, bucket = bucket, targetScore = 0, foreignScore = 1, wordCount = 0)
                    } else {
                        val scores = scoreLatinLanguages(text)
                        val targetScore = scores[targetBase] ?: 0
                        val foreignScore = scores.entries.sumOf { (lang, s) -> if (lang != targetBase) s else 0 }
                        val wordCount = WORD_TOKEN_REGEX.findAll(text).count()
                        if (foreignScore > 0) {
                            foreignSignalLines++
                        } else if (targetScore > 0) {
                            explicitTargetLines++
                        }
                        EvaluatedLine(pair, translatable = true, bucket = bucket, targetScore = targetScore, foreignScore = foreignScore, wordCount = wordCount)
                    }
                }
            }

            // Treat neutral/slang Latin lines (targetScore == 0, foreignScore == 0) as target language
            // only when the song shows consistent target-language lyrics and zero foreign-language lines.
            val monolingualTargetSong = isSupportedLatinTarget &&
                foreignSignalLines == 0 &&
                explicitTargetLines >= 1 &&
                (translatableCount <= 2 || explicitTargetLines >= (translatableCount * 0.55f))

            val needed = ArrayList<Pair<Int, String>>(lines.size)
            var skippedTargetCount = 0
            for (item in evaluated) {
                if (!item.translatable) continue
                val skipLine = when {
                    item.bucket != ScriptBucket.LATIN ->
                        item.bucket != ScriptBucket.MIXED &&
                            isScriptAlreadyInTargetLanguage(item.pair.second, item.bucket, targetBase, entireLyricsHasKana)
                    !isSupportedLatinTarget -> false
                    item.foreignScore > 0 -> false
                    item.targetScore >= 2 -> true
                    item.targetScore == 1 && (item.wordCount <= 5 || hasExclusiveTargetDiacritic(item.pair.second, targetBase) || monolingualTargetSong) -> true
                    monolingualTargetSong -> true
                    else -> false
                }
                if (skipLine) {
                    skippedTargetCount++
                } else {
                    needed.add(item.pair)
                }
            }

            return LineFilterResult(
                linesToTranslate = needed,
                skippedTargetLanguageCount = skippedTargetCount
            )
        }

        fun areAllLinesInTargetLanguage(lyrics: Lyrics, targetLanguageCode: String): Boolean {
            val lines = extractTranslatableLines(lyrics)
            if (lines.isEmpty()) return false
            val normalizedLang = targetLanguageCode.trim().ifBlank { "es" }
            val entireLyricsHasKana = lines.any { (_, text) ->
                MultiLangRomanizer.isJapanese(text, entireLyricsHasKana = false)
            }
            val result = filterLinesNeedingTranslation(lines, normalizedLang, entireLyricsHasKana)
            return result.linesToTranslate.isEmpty() && result.skippedTargetLanguageCount > 0
        }
    }
}
