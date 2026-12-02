package com.fabian.player.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.util.lerp
import com.fabian.player.data.model.SyncedLine
import com.fabian.player.data.model.SyncedWord
import com.fabian.player.data.preferences.LyricsWordHighlightStyle
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * One visual word: the syllables that no whitespace separates, drawn as a single text run so
 * "whis" + "per" reads as "whisper" and can only wrap at real word boundaries.
 */
@Immutable
internal class LyricClusterText(
    val words: List<SyncedWord>,
    val text: String,
    /** Offset in [text] where each syllable of [words] starts. */
    val syllableStarts: IntArray
) {
    val startTimeMs: Long get() = words.first().time.toLong()

    fun syllableEnd(index: Int): Int = syllableStarts.getOrNull(index + 1) ?: text.length
}

internal fun buildClusterText(words: List<SyncedWord>): LyricClusterText {
    val starts = IntArray(words.size)
    val text = buildString {
        words.forEachIndexed { index, word ->
            starts[index] = length
            append(word.word)
        }
    }
    return LyricClusterText(words = words, text = text, syllableStarts = starts)
}

/** Sanitized, clustered syllables of a line or of its backing vocals; null when nothing is timed. */
internal fun buildLyricClusters(words: List<SyncedWord>?): List<LyricClusterText>? =
    words
        ?.let(::sanitizeSyncedWords)
        ?.takeIf { it.isNotEmpty() }
        ?.let(::clusterSyncedWords)
        ?.map { buildClusterText(it.words) }

/**
 * Builds proportional word/syllable clusters per visual sub-line when a synced lyric line
 * only has line-level timestamps (`line.words == null`), so Gradient Sweep, Fade, and Instant
 * work consistently across standard LRC files as well as word-timed lyrics.
 */
internal fun buildFallbackLineWordParagraphs(
    text: String,
    lineStartMs: Long,
    lineEndMs: Long
): List<List<LyricClusterText>> {
    if (text.isBlank()) return emptyList()
    val safeStartMs = lineStartMs.coerceAtLeast(0L)
    val availableSpanMs = (lineEndMs - safeStartMs).coerceAtLeast(1L)

    val rawSubLines = text.split('\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    if (rawSubLines.isEmpty()) return emptyList()

    data class FallbackUnit(
        val lineIndex: Int,
        val clusterIndex: Int,
        val startsNewWord: Boolean,
        val text: String,
        val weight: Float
    )

    val units = mutableListOf<FallbackUnit>()
    rawSubLines.forEachIndexed { lineIndex, subLine ->
        var clusterIndex = 0
        var idx = 0
        while (idx < subLine.length) {
            while (idx < subLine.length && subLine[idx].isWhitespace()) idx++
            if (idx >= subLine.length) break
            val tokenStart = idx
            while (idx < subLine.length && !subLine[idx].isWhitespace()) idx++
            val token = subLine.substring(tokenStart, idx)
            val segments = splitFallbackTokenIntoUnits(token)
            segments.forEachIndexed { segIdx, segText ->
                units += FallbackUnit(
                    lineIndex = lineIndex,
                    clusterIndex = clusterIndex,
                    startsNewWord = segIdx == 0,
                    text = segText,
                    weight = fallbackUnitWeight(segText)
                )
            }
            clusterIndex++
        }
    }
    if (units.isEmpty()) return emptyList()

    val totalWeight = units.sumOf { it.weight.toDouble() }.toFloat().coerceAtLeast(1f)
    val naturalMs = ((totalWeight * 165f).roundToLong() + units.size * 150L).coerceIn(1_400L, 7_500L)
    val gapThresholdMs = maxOf((naturalMs * 2.4f).roundToLong(), 8_500L)
    val activeSpanMs = if (availableSpanMs > gapThresholdMs) {
        (naturalMs * 1.35f).roundToLong().coerceIn(naturalMs, 7_500L).coerceAtMost(availableSpanMs)
    } else {
        maxOf(units.size.toLong().coerceAtMost(availableSpanMs), (availableSpanMs * 0.98f).roundToLong())
    }

    val paragraphBuckets = MutableList(rawSubLines.size) { mutableMapOf<Int, MutableList<SyncedWord>>() }
    var elapsedWeight = 0f
    units.forEachIndexed { index, unit ->
        val startOffset = ((elapsedWeight / totalWeight) * activeSpanMs).roundToLong()
        elapsedWeight += unit.weight
        val endOffset = if (index == units.lastIndex) {
            activeSpanMs
        } else {
            ((elapsedWeight / totalWeight) * activeSpanMs).roundToLong()
        }.coerceAtLeast(startOffset + 1L)
        val wordStartMs = (safeStartMs + startOffset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val wordEndMs = (safeStartMs + endOffset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val bucket = paragraphBuckets[unit.lineIndex].getOrPut(unit.clusterIndex) { mutableListOf() }
        bucket += SyncedWord(
            time = wordStartMs,
            word = unit.text,
            startsNewWord = unit.startsNewWord,
            endTime = wordEndMs.takeIf { it > wordStartMs }
        )
    }

    return paragraphBuckets.mapNotNull { clustersMap ->
        clustersMap.entries
            .sortedBy { it.key }
            .map { buildClusterText(it.value) }
            .takeIf { it.isNotEmpty() }
    }
}

private fun splitFallbackTokenIntoUnits(token: String): List<String> {
    if (token.isEmpty()) return emptyList()
    val hasUnspacedScript = token.any(::isUnspacedScriptChar)
    if (!hasUnspacedScript) return listOf(token)

    val result = mutableListOf<String>()
    val latinRun = StringBuilder()
    var i = 0
    while (i < token.length) {
        val cp = token.codePointAt(i)
        val charCount = Character.charCount(cp)
        val nextStart = collectClusterEnd(token, i + charCount)
        val grapheme = token.substring(i, nextStart)

        if (isUnspacedScriptCodePoint(cp)) {
            if (latinRun.isNotEmpty()) {
                result += latinRun.toString()
                latinRun.clear()
            }
            result += grapheme
        } else if (grapheme.length == 1 && !Character.isLetterOrDigit(cp) && result.isNotEmpty() && latinRun.isEmpty()) {
            // Attach trailing punctuation directly to the preceding CJK syllable.
            result[result.lastIndex] = result.last() + grapheme
        } else {
            latinRun.append(grapheme)
        }
        i = nextStart
    }
    if (latinRun.isNotEmpty()) {
        result += latinRun.toString()
    }
    return result.ifEmpty { listOf(token) }
}

private fun collectClusterEnd(text: String, startIndex: Int): Int {
    var cursor = startIndex
    while (cursor < text.length) {
        val cp = text.codePointAt(cursor)
        val type = Character.getType(cp).toByte()
        if (type == Character.NON_SPACING_MARK ||
            type == Character.ENCLOSING_MARK ||
            type == Character.COMBINING_SPACING_MARK ||
            cp == 0xFE0E ||
            cp == 0xFE0F
        ) {
            cursor += Character.charCount(cp)
        } else {
            break
        }
    }
    return cursor
}

private fun isUnspacedScriptChar(ch: Char): Boolean = isUnspacedScriptCodePoint(ch.code)

private fun isUnspacedScriptCodePoint(cp: Int): Boolean {
    val block = Character.UnicodeBlock.of(cp)
    return block == Character.UnicodeBlock.HIRAGANA ||
        block == Character.UnicodeBlock.KATAKANA ||
        block == Character.UnicodeBlock.KATAKANA_PHONETIC_EXTENSIONS ||
        block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
        block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
        block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
        block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
        block == Character.UnicodeBlock.HANGUL_JAMO ||
        block == Character.UnicodeBlock.HANGUL_COMPATIBILITY_JAMO ||
        block == Character.UnicodeBlock.THAI
}

private fun fallbackUnitWeight(unit: String): Float {
    var weight = 0f
    var i = 0
    while (i < unit.length) {
        val cp = unit.codePointAt(i)
        weight += when {
            isUnspacedScriptCodePoint(cp) -> 2.4f
            Character.isLetterOrDigit(cp) -> 1.0f
            else -> 0.25f
        }
        i += Character.charCount(cp)
    }
    return (weight + 0.5f).coerceAtLeast(0.8f)
}

internal enum class LyricWordPhase {
    Future,
    Active,
    Completed
}

/** Where the highlight is inside a word: the syllable being sung and how far through it. */
internal data class ClusterHighlightFrame(
    /** Index of the syllable being sung, or -1 before the word starts. */
    val syllableIndex: Int,
    /** Progress through that syllable, from 0 to 1. */
    val fraction: Float
) {
    companion object {
        val NotStarted = ClusterHighlightFrame(syllableIndex = -1, fraction = 0f)
    }
}

/** How long the last syllable of a line sweeps when the file gives no end for it. */
internal const val MAX_TRAILING_SYLLABLE_SWEEP_MS = 1_200L
private const val MAX_WORD_EMPHASIS_DURATION_MS = 240L
private const val ACTIVE_WORD_SCALE_DELTA = 0.08f

/** Width of the soft sweep edge, relative to the font size. */
private const val SWEEP_FEATHER_EM = 0.5f

/** Singer numbers from this value up sing together (Apple Music's `v1000`) and stay centered. */
internal const val GROUP_VOICE = 1_000

/**
 * Index of the word being sung: the last one that has started, or -1 outside
 * [rangeStartMs]..<[rangeEndMs]. Completed words are those before it.
 */
internal fun resolveActiveClusterIndex(
    clusterStartTimes: List<Long>,
    positionMs: Long,
    rangeStartMs: Long,
    rangeEndMs: Long
): Int {
    if (positionMs < rangeStartMs || positionMs >= rangeEndMs) return -1
    return clusterStartTimes.indexOfLast { it <= positionMs }
}

internal fun resolveSyllableEndMs(
    words: List<SyncedWord>,
    index: Int,
    nextClusterStartMs: Long?,
    lineEndMs: Long
): Long {
    val word = words[index]
    val startMs = word.time.toLong()
    val endMs = word.endTime?.toLong()?.takeIf { it > startMs }
        ?: words.getOrNull(index + 1)?.time?.toLong()
        ?: nextClusterStartMs
        ?: (startMs + MAX_TRAILING_SYLLABLE_SWEEP_MS)
    return normalizeWordEndTime(
        currentWordTimeMs = startMs,
        nextWordTimeMs = endMs,
        lineEndTimeMs = lineEndMs
    )
}

/**
 * Timestamp-driven progress through a word, so the sweep keeps pace with the singer: a held
 * syllable sweeps slowly, a syllable with a known end finishes early, and the last syllable
 * of a line without an end sweeps for at most [MAX_TRAILING_SYLLABLE_SWEEP_MS].
 */
internal fun resolveClusterHighlightFrame(
    words: List<SyncedWord>,
    positionMs: Long,
    nextClusterStartMs: Long?,
    lineEndMs: Long
): ClusterHighlightFrame {
    val index = words.indexOfLast { it.time.toLong() <= positionMs }
    if (index < 0) return ClusterHighlightFrame.NotStarted
    val startMs = words[index].time.toLong()
    val endMs = resolveSyllableEndMs(words, index, nextClusterStartMs, lineEndMs)
    val fraction = ((positionMs - startMs).toFloat() / (endMs - startMs).toFloat()).coerceIn(0f, 1f)
    return ClusterHighlightFrame(syllableIndex = index, fraction = fraction)
}

/**
 * A short pop when a word starts, settling within [MAX_WORD_EMPHASIS_DURATION_MS]. Applied in a
 * graphics layer so it never changes layout; reduced-motion users always get the stable 1x size.
 */
internal fun resolveWordEmphasisScale(
    positionMs: Long,
    wordStartMs: Long,
    wordEndMs: Long,
    motionEnabled: Boolean
): Float {
    if (!motionEnabled || positionMs < wordStartMs) return 1f
    val emphasisEnd = minOf(wordEndMs, wordStartMs + MAX_WORD_EMPHASIS_DURATION_MS)
        .coerceAtLeast(wordStartMs + 1L)
    val progress = ((positionMs - wordStartMs).toFloat() / (emphasisEnd - wordStartMs).toFloat())
        .coerceIn(0f, 1f)
    return 1f + ACTIVE_WORD_SCALE_DELTA * (1f - progress)
}

/**
 * Side of a line in the duet layout: odd singers on the left, even singers on the right and
 * groups in the middle. Lines without a singer keep the alignment the user picked.
 */
internal fun resolveLineAlignment(
    voice: Int?,
    userAlignment: String,
    duetLayout: Boolean
): String = when {
    !duetLayout || voice == null || voice <= 0 -> userAlignment
    voice >= GROUP_VOICE -> "center"
    voice % 2 == 1 -> "left"
    else -> "right"
}

/** The duet layout only makes sense when at least two different singers are marked. */
internal fun hasMultipleVoices(lines: List<SyncedLine>): Boolean {
    val voices = HashSet<Int>()
    for (line in lines) {
        line.voice?.let(voices::add)
        if (voices.size >= 2) return true
    }
    return false
}

/**
 * Lays out the words of a line (or of its backing vocals) and highlights them as they are
 * sung. Only the word being sung reads the playback position, and only in its layer and draw
 * blocks, so playback does not recompose the line every frame.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SyncedWordFlow(
    clusters: List<LyricClusterText>,
    positionProvider: () -> Long,
    rangeStartMs: Long,
    rangeEndMs: Long,
    style: TextStyle,
    fontWeight: FontWeight,
    reserveBoldWidth: Boolean,
    highlightedColor: Color,
    unhighlightedColor: Color,
    highlightStyle: LyricsWordHighlightStyle,
    emphasisEnabled: Boolean,
    lyricsAlignment: String,
    modifier: Modifier = Modifier,
    isCurrentLine: Boolean = true
) {
    val clusterStartTimes = remember(clusters) { clusters.map { it.startTimeMs } }
    // A word wider than the row (a whole CJK line has no spaces) wraps inside its own text.
    val textAlign = when (lyricsAlignment) {
        "center" -> TextAlign.Center
        "right" -> TextAlign.Right
        else -> TextAlign.Left
    }
    val activeClusterIndex = if (isCurrentLine) {
        remember(clusterStartTimes, rangeStartMs, rangeEndMs, positionProvider) {
            derivedStateOf {
                resolveActiveClusterIndex(clusterStartTimes, positionProvider(), rangeStartMs, rangeEndMs)
            }
        }.value
    } else {
        -1
    }

    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = when (lyricsAlignment) {
            "center" -> Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally)
            "right" -> Arrangement.spacedBy(3.dp, Alignment.End)
            else -> Arrangement.spacedBy(3.dp, Alignment.Start)
        },
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        clusters.forEachIndexed { index, cluster ->
            val phase = when {
                activeClusterIndex < 0 || index > activeClusterIndex -> LyricWordPhase.Future
                index < activeClusterIndex -> LyricWordPhase.Completed
                else -> LyricWordPhase.Active
            }
            key(index) {
                LyricWordCluster(
                    cluster = cluster,
                    phase = phase,
                    positionProvider = positionProvider,
                    nextClusterStartMs = clusterStartTimes.getOrNull(index + 1),
                    lineEndMs = rangeEndMs,
                    style = style,
                    fontWeight = fontWeight,
                    reserveBoldWidth = reserveBoldWidth,
                    highlightedColor = highlightedColor,
                    unhighlightedColor = unhighlightedColor,
                    highlightStyle = highlightStyle,
                    emphasisEnabled = emphasisEnabled,
                    textAlign = textAlign
                )
            }
        }
    }
}

@Composable
private fun LyricWordCluster(
    cluster: LyricClusterText,
    phase: LyricWordPhase,
    positionProvider: () -> Long,
    nextClusterStartMs: Long?,
    lineEndMs: Long,
    style: TextStyle,
    fontWeight: FontWeight,
    reserveBoldWidth: Boolean,
    highlightedColor: Color,
    unhighlightedColor: Color,
    highlightStyle: LyricsWordHighlightStyle,
    emphasisEnabled: Boolean,
    textAlign: TextAlign
) {
    val isActive = phase == LyricWordPhase.Active
    val density = LocalDensity.current
    val featherPx = remember(style.fontSize, density) {
        with(density) { if (style.fontSize.isSpecified) style.fontSize.toPx() * SWEEP_FEATHER_EM else 8.dp.toPx() }
    }
    var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }

    val emphasisModifier = if (isActive && emphasisEnabled && highlightStyle == LyricsWordHighlightStyle.WIPE) {
        Modifier.graphicsLayer {
            val scale = resolveWordEmphasisScale(
                positionMs = positionProvider(),
                wordStartMs = cluster.startTimeMs,
                wordEndMs = nextClusterStartMs ?: lineEndMs,
                motionEnabled = true
            )
            scaleX = scale
            scaleY = scale
        }
    } else {
        Modifier
    }
    val sweepModifier = if (isActive) {
        Modifier.drawWithContent {
            val layout = textLayoutResult
            if (layout == null || layout.layoutInput.text.text != cluster.text) {
                drawContent()
                return@drawWithContent
            }
            val frame = resolveClusterHighlightFrame(
                words = cluster.words,
                positionMs = positionProvider(),
                nextClusterStartMs = nextClusterStartMs,
                lineEndMs = lineEndMs
            )
            if (frame.syllableIndex < 0) {
                drawContent()
                return@drawWithContent
            }
            if (highlightStyle == LyricsWordHighlightStyle.WIPE) {
                drawContent()
            }
            drawSungPortion(
                layout = layout,
                cluster = cluster,
                frame = frame,
                style = highlightStyle,
                color = highlightedColor,
                unhighlightedColor = unhighlightedColor,
                featherPx = featherPx
            )
        }
    } else {
        Modifier
    }

    Box(modifier = emphasisModifier, contentAlignment = Alignment.Center) {
        if (reserveBoldWidth) {
            // The line turns bold while it is sung; reserving the bold width keeps it from rewrapping.
            Text(
                text = cluster.text,
                style = style,
                color = Color.Transparent,
                fontWeight = FontWeight.Bold,
                textAlign = textAlign,
                modifier = Modifier.clearAndSetSemantics { }
            )
        }
        Text(
            text = cluster.text,
            style = style,
            color = if (phase == LyricWordPhase.Completed) highlightedColor else unhighlightedColor,
            fontWeight = fontWeight,
            textAlign = textAlign,
            onTextLayout = { textLayoutResult = it },
            modifier = sweepModifier
        )
    }
}

/**
 * Paints the sung part of a word over its dim base in [color]. Visual lines before the syllable
 * being sung are fully lit; the [style] decides how the syllable itself lights up.
 */
private fun DrawScope.drawSungPortion(
    layout: TextLayoutResult,
    cluster: LyricClusterText,
    frame: ClusterHighlightFrame,
    style: LyricsWordHighlightStyle,
    color: Color,
    unhighlightedColor: Color,
    featherPx: Float
) {
    val syllable = frame.syllableIndex
    if (syllable < 0 || layout.layoutInput.text.text != cluster.text) return
    val syllableStart = cluster.syllableStarts[syllable]
    val syllableEnd = cluster.syllableEnd(syllable)
    if (syllableEnd <= syllableStart) return

    val span = resolveSyllableSpan(layout, syllableStart, syllableEnd)
    val isLastSyllable = syllableEnd >= cluster.text.length
    val open = Float.POSITIVE_INFINITY
    val drawSpan = if (isLastSyllable) {
        SyllableSpan(
            startLine = span.startLine,
            endLine = span.endLine,
            fromX = span.fromX,
            toX = if (span.rtl) -open else open,
            rtl = span.rtl
        )
    } else {
        span
    }

    if (style != LyricsWordHighlightStyle.WIPE) {
        val easedFraction = if (style == LyricsWordHighlightStyle.FADE) {
            val t = frame.fraction.coerceIn(0f, 1f)
            t * t * (3f - 2f * t)
        } else {
            1f
        }
        val activeColor = if (style == LyricsWordHighlightStyle.FADE) {
            lerpColor(unhighlightedColor, color, easedFraction)
        } else {
            color
        }
        forEachLitPart(drawSpan, easedFraction) { line, left, right, alpha ->
            val partColor = if (alpha >= 1f) color else activeColor
            clipLine(layout, line) {
                clipBetween(left, right) { drawText(layout, color = partColor, alpha = 1f) }
            }
        }
        if (!isLastSyllable) {
            forEachUnlitPart(span, layout.lineCount) { line, left, right ->
                clipLine(layout, line) {
                    clipBetween(left, right) { drawText(layout, color = unhighlightedColor, alpha = 1f) }
                }
            }
        }
        return
    }

    val startsLine = syllableStart == 0 || layout.getLineForOffset(syllableStart - 1) != span.startLine
    val endsLine = syllableEnd >= layout.layoutInput.text.length ||
        layout.getLineForOffset(syllableEnd) != span.startLine

    if (span.startLine == span.endLine) {
        for (line in 0 until span.startLine) {
            clipLine(layout, line) { drawText(layout, color = color, alpha = 1f) }
        }
        if (!startsLine) {
            clipLine(layout, span.startLine) {
                if (span.rtl) {
                    clipBetween(span.fromX, open) { drawText(layout, color = color, alpha = 1f) }
                } else {
                    clipBetween(-open, span.fromX) { drawText(layout, color = color, alpha = 1f) }
                }
            }
        }
        val syllableWidth = abs(span.toX - span.fromX)
        val effectiveFeather = minOf(featherPx, maxOf(8f, syllableWidth * 0.65f)).coerceAtLeast(4f)
        val half = effectiveFeather / 2f
        val outward = if (span.rtl) -half else half
        val edgeX = lerp(span.fromX - outward, span.toX + outward, frame.fraction)
        val litTowardsLeft = !span.rtl
        val brush = Brush.horizontalGradient(
            colors = listOf(color, color.copy(alpha = 0f)),
            startX = if (litTowardsLeft) edgeX - half else edgeX + half,
            endX = if (litTowardsLeft) edgeX + half else edgeX - half
        )
        val clipLeft = if (span.rtl) {
            if (endsLine) -open else span.toX
        } else {
            if (startsLine) -open else span.fromX
        }
        val clipRight = if (span.rtl) {
            if (startsLine) open else span.fromX
        } else {
            if (endsLine) open else span.toX
        }
        clipLine(layout, span.startLine) {
            clipBetween(clipLeft, clipRight) {
                // Without an explicit alpha the brush takes the dim base text's alpha.
                drawText(layout, brush = brush, alpha = 1f)
            }
        }
        return
    }

    val safeFeather = featherPx.coerceAtLeast(4f)
    val edge = resolveSweepEdge(layout, span, syllableStart, syllableEnd, frame.fraction, safeFeather)
    for (line in 0 until edge.line) {
        clipLine(layout, line) { drawText(layout, color = color, alpha = 1f) }
    }
    val litTowardsLeft = !span.rtl
    val half = safeFeather / 2f
    val brush = Brush.horizontalGradient(
        colors = listOf(color, color.copy(alpha = 0f)),
        startX = if (litTowardsLeft) edge.x - half else edge.x + half,
        endX = if (litTowardsLeft) edge.x + half else edge.x - half
    )
    clipLine(layout, edge.line) {
        // Without an explicit alpha the brush takes the dim base text's alpha.
        drawText(layout, brush = brush, alpha = 1f)
    }
}

/** Where the syllable being sung sits in its word's text, which may wrap over several lines. */
internal class SyllableSpan(
    val startLine: Int,
    val endLine: Int,
    /** Leading edge of the syllable's first character, on [startLine]. */
    val fromX: Float,
    /** Trailing edge of the syllable's last character, on [endLine]. */
    val toX: Float,
    val rtl: Boolean
)

private fun resolveSyllableSpan(layout: TextLayoutResult, syllableStart: Int, syllableEnd: Int): SyllableSpan {
    val rtl = layout.getBidiRunDirection(syllableStart) == ResolvedTextDirection.Rtl
    val first = layout.getBoundingBox(syllableStart)
    val last = layout.getBoundingBox(syllableEnd - 1)
    return SyllableSpan(
        startLine = layout.getLineForOffset(syllableStart),
        endLine = layout.getLineForOffset(syllableEnd - 1),
        fromX = if (rtl) first.right else first.left,
        toX = if (rtl) last.left else last.right,
        rtl = rtl
    )
}

/**
 * The lit parts of a word for the Instant and Fade styles, one [part] per piece of a visual line
 * with its horizontal bounds (infinite where the piece runs to the line's edge) and alpha: what
 * was sung before the syllable at full strength, and the whole syllable, on every line it wraps
 * over, at [syllableAlpha].
 */
internal inline fun forEachLitPart(
    span: SyllableSpan,
    syllableAlpha: Float,
    part: (line: Int, left: Float, right: Float, alpha: Float) -> Unit
) {
    val open = Float.POSITIVE_INFINITY
    if (syllableAlpha >= 1f) {
        // A fully lit syllable joins what was sung before it: lit up to its last character.
        for (line in 0 until span.endLine) part(line, -open, open, 1f)
        if (span.rtl) part(span.endLine, span.toX, open, 1f) else part(span.endLine, -open, span.toX, 1f)
        return
    }

    for (line in 0 until span.startLine) part(line, -open, open, 1f)
    // Earlier syllables on the line where this one starts.
    if (span.rtl) part(span.startLine, span.fromX, open, 1f) else part(span.startLine, -open, span.fromX, 1f)
    if (span.startLine == span.endLine) {
        part(span.startLine, minOf(span.fromX, span.toX), maxOf(span.fromX, span.toX), syllableAlpha)
        return
    }
    if (span.rtl) {
        part(span.startLine, -open, span.fromX, syllableAlpha)
    } else {
        part(span.startLine, span.fromX, open, syllableAlpha)
    }
    for (line in span.startLine + 1 until span.endLine) part(line, -open, open, syllableAlpha)
    if (span.rtl) {
        part(span.endLine, span.toX, open, syllableAlpha)
    } else {
        part(span.endLine, -open, span.toX, syllableAlpha)
    }
}

/** Future (unlit) regions of a cluster after the active [span]. */
internal inline fun forEachUnlitPart(
    span: SyllableSpan,
    lineCount: Int,
    part: (line: Int, left: Float, right: Float) -> Unit
) {
    val open = Float.POSITIVE_INFINITY
    if (span.endLine < lineCount) {
        if (span.rtl) {
            part(span.endLine, -open, span.toX)
        } else {
            part(span.endLine, span.toX, open)
        }
    }
    for (line in (span.endLine + 1) until lineCount) {
        part(line, -open, open)
    }
}

/** Where the soft edge of the gradient sweep sits: on [line], at [x]. */
private class SweepEdge(val line: Int, val x: Float)

private fun resolveSweepEdge(
    layout: TextLayoutResult,
    span: SyllableSpan,
    syllableStart: Int,
    syllableEnd: Int,
    fraction: Float,
    featherPx: Float
): SweepEdge {
    if (span.startLine != span.endLine) {
        // A syllable broken over lines: follow it character by character.
        val position = syllableStart + fraction * (syllableEnd - syllableStart)
        val charIndex = position.toInt().coerceIn(syllableStart, syllableEnd - 1)
        val box = layout.getBoundingBox(charIndex)
        val charFraction = position - charIndex
        val x = if (span.rtl) lerp(box.right, box.left, charFraction) else lerp(box.left, box.right, charFraction)
        return SweepEdge(layout.getLineForOffset(charIndex), x)
    }

    // At the outer edges of a word the soft edge runs fully off the glyphs, so the word
    // starts fully dim and ends fully lit instead of snapping when the next word starts.
    val outward = if (span.rtl) -featherPx / 2f else featherPx / 2f
    val startsLine = syllableStart == 0 || layout.getLineForOffset(syllableStart - 1) != span.startLine
    val endsLine = syllableEnd >= layout.layoutInput.text.length ||
        layout.getLineForOffset(syllableEnd) != span.startLine
    val sweepFromX = if (startsLine) span.fromX - outward else span.fromX
    val sweepToX = if (endsLine) span.toX + outward else span.toX
    return SweepEdge(span.startLine, lerp(sweepFromX, sweepToX, fraction))
}

/** Clips to one visual line; the first and last lines stay open so tall accents are not cut. */
private inline fun DrawScope.clipLine(layout: TextLayoutResult, line: Int, block: DrawScope.() -> Unit) {
    val overflow = size.height + size.width
    clipRect(
        left = -overflow,
        top = if (line == 0) -overflow else layout.getLineTop(line),
        right = size.width + overflow,
        bottom = if (line == layout.lineCount - 1) size.height + overflow else layout.getLineBottom(line),
        block = block
    )
}

/** Clips to the strip between [left] and [right]; infinite bounds stay open past the glyphs. */
private inline fun DrawScope.clipBetween(left: Float, right: Float, block: DrawScope.() -> Unit) {
    val overflow = size.height + size.width
    clipRect(
        left = left.coerceAtLeast(-overflow),
        top = -overflow,
        right = right.coerceAtMost(size.width + overflow),
        bottom = size.height + overflow,
        block = block
    )
}
