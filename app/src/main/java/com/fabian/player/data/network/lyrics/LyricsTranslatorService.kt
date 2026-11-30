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
    val fallbackReason: String? = null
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

        val entireLyricsHasKana = linesToTranslate.any { (_, text) ->
            MultiLangRomanizer.isJapanese(text, entireLyricsHasKana = false)
        }

        // Deduplicate identical lines (choruses/refrains) to cut API usage and avoid rate limits.
        val uniqueTexts = linesToTranslate.map { it.second }.distinct()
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
                val expanded = expandUniqueTranslations(linesToTranslate, uniqueTexts, uniqueTranslated)
                val updatedLyrics = applyTranslationsToLyrics(
                    lyrics = lyrics,
                    translated = expanded,
                    entireLyricsHasKana = entireLyricsHasKana,
                    targetLanguageCode = normalizedLang
                )
                writeCachedLyrics(cacheFile, updatedLyrics)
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
                    val expanded = expandUniqueTranslations(linesToTranslate, uniqueTexts, uniqueFallback)
                    val updatedLyrics = applyTranslationsToLyrics(
                        lyrics = lyrics,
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
                    writeCachedLyrics(freeCache, updatedLyrics)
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
            val expanded = expandUniqueTranslations(linesToTranslate, uniqueTexts, uniqueFallback)
            val updatedLyrics = applyTranslationsToLyrics(
                lyrics = lyrics,
                translated = expanded,
                entireLyricsHasKana = entireLyricsHasKana,
                targetLanguageCode = normalizedLang
            )
            writeCachedLyrics(cacheFile, updatedLyrics)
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
    }

    private fun clearCacheForSong(songId: String, targetLang: String) {
        val prefix = "${safeFilePart(songId)}_${safeFilePart(targetLang)}_"
        cacheDir.listFiles { file -> file.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    fun clearAllCache() {
        cacheDir.listFiles()?.forEach { it.delete() }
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
            val entry = results[idx]
            val candidate = entry?.translation?.trim().orEmpty()
            candidate.isEmpty() ||
                containsUntranslatedForeignScript(candidate, targetLanguageCode) ||
                isEffectivelyUnchanged(originalText, candidate)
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
        // are segmented by script and translated segment-by-segment.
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

        if (classifyScriptBucket(clean) == ScriptBucket.MIXED) {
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
                    val translatedSeg = if (segment.bucket == ScriptBucket.LATIN) {
                        translateLatinClauseOrLine(trimmedSeg, targetLanguageCode, segmentCache)
                    } else {
                        translateSegmentCached(trimmedSeg, targetLanguageCode, segmentCache).text
                    }
                    if (leadingSpace.isNotEmpty()) {
                        rebuilt.append(leadingSpace)
                    } else if (rebuilt.isNotEmpty() && !rebuilt.last().isWhitespace() &&
                        translatedSeg.firstOrNull()?.isLetterOrDigit() == true &&
                        rebuilt.last().isLetterOrDigit()
                    ) {
                        rebuilt.append(' ')
                    }
                    rebuilt.append(translatedSeg.trim())
                    if (trailingSpace.isNotEmpty()) {
                        rebuilt.append(trailingSpace)
                    }
                }
                val assembled = rebuilt.toString().replace(Regex(" {2,}"), " ").trim()
                if (assembled.isNotEmpty()) return assembled
            }
        }

        val wholeResult = translateSegmentCached(clean, targetLanguageCode, segmentCache)
        if (!isEffectivelyUnchanged(clean, wholeResult.text) &&
            !containsUntranslatedForeignScript(wholeResult.text, targetLanguageCode)
        ) {
            return wholeResult.text.trim()
        }

        // If the line came back unchanged AND the translator thinks it's already in targetBase,
        // check whether the line contains a second Latin language (code-switching) inside clauses/halves.
        val detected = wholeResult.detectedSourceLang?.let(::normalizeBaseLanguage)
        if (detected == null || detected == targetBase) {
            val clauseTranslated = translateLatinClauseOrLine(clean, targetLanguageCode, segmentCache)
            if (!isEffectivelyUnchanged(clean, clauseTranslated)) {
                return clauseTranslated
            }
        }

        return wholeResult.text.trim().ifEmpty { clean }
    }

    private suspend fun translateLatinClauseOrLine(
        text: String,
        targetLanguageCode: String,
        segmentCache: MutableMap<String, FreeTranslateResult>
    ): String {
        val targetBase = normalizeBaseLanguage(targetLanguageCode)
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
                val res = translateSegmentCached(trimmed, targetLanguageCode, segmentCache)
                val partLang = res.detectedSourceLang?.let(::normalizeBaseLanguage)
                val accepted = if (partLang != null && partLang != targetBase && !isEffectivelyUnchanged(trimmed, res.text)) {
                    anyChanged = true
                    res.text.trim()
                } else {
                    trimmed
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
            val leftRes = translateSegmentCached(left, targetLanguageCode, segmentCache)
            val rightRes = translateSegmentCached(right, targetLanguageCode, segmentCache)
            val leftLang = leftRes.detectedSourceLang?.let(::normalizeBaseLanguage)
            val rightLang = rightRes.detectedSourceLang?.let(::normalizeBaseLanguage)
            val leftChanged = leftLang != null && leftLang != targetBase && !isEffectivelyUnchanged(left, leftRes.text)
            val rightChanged = rightLang != null && rightLang != targetBase && !isEffectivelyUnchanged(right, rightRes.text)
            if (leftChanged || rightChanged) {
                val resolvedLeft = if (leftChanged) leftRes.text.trim() else left
                val resolvedRight = if (rightChanged) rightRes.text.trim() else right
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

        // 1. Direct match with current model / mode (v4 schema)
        readCachedLyrics(cacheFileFor(songId, normalizedLang, primaryFingerprint, hash))
            ?.let { return@withContext backfillPlainFromSynced(it) }

        // 2. Direct match with alternative mode (free vs gemini, v4 schema)
        readCachedLyrics(cacheFileFor(songId, normalizedLang, altFingerprint, hash))
            ?.let { return@withContext backfillPlainFromSynced(it) }

        // 3. Any v4 cached file for this song and targetLang matching current lyrics contentHash
        val songPrefix = "${safeFilePart(songId)}_${safeFilePart(normalizedLang)}_${CACHE_SCHEMA_TAG}_"
        val hashSuffix = "_${hash}.json"
        val candidate = cacheDir.listFiles { file ->
            file.name.startsWith(songPrefix) && file.name.endsWith(".json")
        }?.firstNotNullOfOrNull { file ->
            readCachedLyrics(file)?.takeIf { parsed ->
                file.name.endsWith(hashSuffix) || contentHash(stripTranslations(parsed)) == hash
            }
        }
        if (candidate != null) return@withContext backfillPlainFromSynced(candidate)

        // 4. Any v4 cached file for the exact targetLang where contentHash matches (e.g. MediaStore songId change)
        val langSchemaMarker = "_${safeFilePart(normalizedLang)}_${CACHE_SCHEMA_TAG}_"
        val fallbackCandidate = cacheDir.listFiles { file ->
            file.name.contains(langSchemaMarker) && file.name.endsWith(hashSuffix)
        }?.firstNotNullOfOrNull { readCachedLyrics(it) }
        if (fallbackCandidate != null) return@withContext backfillPlainFromSynced(fallbackCandidate)

        null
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

    private fun writeCachedLyrics(file: File, lyrics: Lyrics) {
        runCatching {
            val encoded = json.encodeToString(lyrics)
            val tmpFile = File(file.parentFile, "${file.name}.tmp")
            tmpFile.writeText(encoded)
            if (!tmpFile.renameTo(file)) {
                file.writeText(encoded)
                tmpFile.delete()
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
                appendLine("2. Set \"translation\" to a natural, expressive translation of \"text\" into $languageName, translating ALL languages present in the line.")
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
            if (classifyScriptBucket(text) != ScriptBucket.MIXED) {
                return MultiLangRomanizer.romanizeLine(text, entireLyricsHasKana)?.let {
                    MultiLangRomanizer.adaptRomanizationForTargetLanguage(it, targetLanguageCode)
                }
            }
            val segments = splitIntoScriptSegments(text)
            val rebuilt = StringBuilder()
            for (segment in segments) {
                if (!segment.isTranslatable || segment.bucket == ScriptBucket.LATIN || segment.bucket == ScriptBucket.OTHER) {
                    rebuilt.append(segment.text)
                } else {
                    val rom = MultiLangRomanizer.romanizeLine(segment.text, entireLyricsHasKana)?.let {
                        MultiLangRomanizer.adaptRomanizationForTargetLanguage(it, targetLanguageCode)
                    } ?: segment.text
                    rebuilt.append(rom)
                }
            }
            return rebuilt.toString().replace(Regex(" {2,}"), " ").trim().takeIf { it.isNotEmpty() }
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
                    val fallbackRomanization = if (
                        entry?.romanization.isNullOrBlank() &&
                        line.romanization.isNullOrBlank() &&
                        MultiLangRomanizer.isScriptThatNeedsRomanization(line.line)
                    ) {
                        romanizeMixedAware(line.line, entireLyricsHasKana, targetLanguageCode)
                    } else null

                    line.copy(
                        romanization = entry?.romanization ?: line.romanization ?: fallbackRomanization,
                        translation = entry?.translation ?: line.translation
                    )
                }
                return backfillPlainFromSynced(lyrics.copy(synced = updatedSynced))
            }

            val plain = lyrics.plain
            if (!plain.isNullOrEmpty()) {
                val translationsList = plain.mapIndexed { index, raw ->
                    val primary = raw.lineSequence().firstOrNull()?.trim().orEmpty()
                    if (primary.isEmpty()) null else translated[index]?.translation
                }
                val romanizationsList = plain.mapIndexed { index, raw ->
                    val primary = raw.lineSequence().firstOrNull()?.trim().orEmpty()
                    if (primary.isEmpty()) {
                        null
                    } else {
                        translated[index]?.romanization
                            ?: romanizeMixedAware(primary, entireLyricsHasKana, targetLanguageCode)
                    }
                }
                return lyrics.copy(
                    plainTranslations = translationsList,
                    plainRomanizations = romanizationsList
                )
            }

            return lyrics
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
            return lyrics.copy(
                synced = strippedSynced,
                plainTranslations = null,
                plainRomanizations = null
            )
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
                    append("g4:").append(sanitizeModelId(geminiModel)).append(':')
                } else {
                    append("f4:")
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
    }
}
