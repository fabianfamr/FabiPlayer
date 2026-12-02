package com.fabian.player.data.network.lyrics

import android.content.Context
import com.fabian.player.data.model.Lyrics
import com.fabian.player.data.model.SyncedLine
import com.fabian.player.utils.MultiLangRomanizer
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class LyricsTranslatorServiceTest {

    @Test
    fun `extractTranslatableLines skips blank lines while preserving indices`() {
        val lyrics = Lyrics(
            synced = listOf(
                SyncedLine(time = 1000, line = "夢ならばどれほどよかったでしょう"),
                SyncedLine(time = 2000, line = "   "),
                SyncedLine(time = 3000, line = "未だにあなたのことを夢にみる")
            )
        )

        val lines = LyricsTranslatorService.extractTranslatableLines(lyrics)

        assertThat(lines).containsExactly(
            0 to "夢ならばどれほどよかったでしょう",
            2 to "未だにあなたのことを夢にみる"
        ).inOrder()
    }

    @Test
    fun `buildGeminiRequestBody configures structured JSON schema without deprecated sampling params`() {
        val body = LyricsTranslatorService.buildGeminiRequestBody(
            title = "Lemon",
            artist = "Kenshi Yonezu",
            lines = listOf(0 to "夢ならばどれほどよかったでしょう"),
            targetLanguageCode = "es"
        )

        val json = JSONObject(body)
        val genConfig = json.getJSONObject("generationConfig")
        assertThat(genConfig.getString("responseMimeType")).isEqualTo("application/json")
        assertThat(genConfig.has("responseSchema")).isTrue()
        assertThat(genConfig.has("temperature")).isFalse()
        assertThat(genConfig.has("topP")).isFalse()
        assertThat(genConfig.has("topK")).isFalse()

        val promptText = json.getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertThat(promptText).contains("Spanish")
        assertThat(promptText).contains("phonetic pronunciation")
    }

    @Test
    fun `parseGeminiResponse parses lines with romanization and translation`() {
        val responseJson = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "{\"lines\":[{\"index\":0,\"romanization\":\"Yume naraba dorehodo yokatta deshou\",\"translation\":\"Si fuera un sueño, qué bueno habría sido\"}]}"
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val parsed = LyricsTranslatorService.parseGeminiResponse(responseJson)

        assertThat(parsed).hasSize(1)
        assertThat(parsed[0].index).isEqualTo(0)
        assertThat(parsed[0].romanization).isEqualTo("Yume naraba dorehodo yokatta deshou")
        assertThat(parsed[0].translation).isEqualTo("Si fuera un sueño, qué bueno habría sido")
    }

    @Test
    fun `applyTranslationsToLyrics maps synced and plain translations and romanizations`() {
        val synced = Lyrics(
            synced = listOf(
                SyncedLine(time = 1000, line = "こんにちは"),
                SyncedLine(time = 2000, line = "")
            )
        )
        val translatedMap = mapOf(
            0 to TranslatedLyricLine(
                index = 0,
                romanization = "Konnichiwa",
                translation = "Hola"
            )
        )

        val updatedSynced = LyricsTranslatorService.applyTranslationsToLyrics(
            lyrics = synced,
            translated = translatedMap,
            entireLyricsHasKana = true
        )

        assertThat(updatedSynced.synced!![0].romanization).isEqualTo("Konnichiwa")
        assertThat(updatedSynced.synced!![0].translation).isEqualTo("Hola")
        assertThat(updatedSynced.synced!![1].translation).isNull()

        val plain = Lyrics(plain = listOf("こんにちは", "", "さようなら"))
        val updatedPlain = LyricsTranslatorService.applyTranslationsToLyrics(
            lyrics = plain,
            translated = mapOf(
                0 to TranslatedLyricLine(0, "Konnichiwa", "Hola"),
                2 to TranslatedLyricLine(2, "Sayounara", "Adiós")
            ),
            entireLyricsHasKana = true
        )

        assertThat(updatedPlain.plainRomanizations).containsExactly("Konnichiwa", null, "Sayounara").inOrder()
        assertThat(updatedPlain.plainTranslations).containsExactly("Hola", null, "Adiós").inOrder()
    }

    @Test
    fun `parseGoogleTranslateArrayResponse concatenates segments cleanly`() {
        val sample = """[[["Hola\n","Hello\n",null,null,10],["Mundo","World",null,null,10]],null,"en"]"""

        val text = LyricsTranslatorService.parseGoogleTranslateArrayResponse(sample)

        assertThat(text).isEqualTo("Hola\nMundo")
    }

    @Test
    fun `adaptRomanizationForTargetLanguage adjusts phonetics for spanish readers`() {
        val adapted = MultiLangRomanizer.adaptRomanizationForTargetLanguage("Khorosho yest ya lyublyu", "es")

        assertThat(adapted).isEqualTo("Jorosho iest ia liubliu")
        assertThat(MultiLangRomanizer.adaptRomanizationForTargetLanguage("Privet", "en")).isEqualTo("Privet")
        assertThat(
            MultiLangRomanizer.adaptRomanizationForTargetLanguage(
                romanized = "Shisou to yokubou",
                targetLanguageCode = "es",
                skipSemivowelShift = true
            )
        ).isEqualTo("Shisou to yokubou")
    }

    @Test
    fun `applyTranslationsToLyrics preserves stacked bilingual lines without requiring romanization`() {
        val plain = Lyrics(plain = listOf("Hola, esta es la parte de arriba."))
        val updated = LyricsTranslatorService.applyTranslationsToLyrics(
            lyrics = plain,
            translated = mapOf(
                0 to TranslatedLyricLine(
                    index = 0,
                    romanization = null,
                    translation = "Bonjour, voici la partie supérieure."
                )
            ),
            entireLyricsHasKana = false,
            targetLanguageCode = "fr"
        )

        assertThat(updated.plainRomanizations).containsExactly(null)
        assertThat(updated.plainTranslations).containsExactly("Bonjour, voici la partie supérieure.")
    }

    @Test
    fun `geminiEndpointForModel uses configured model and falls back safely on invalid values`() {
        assertThat(LyricsTranslatorService.geminiEndpointForModel("gemini-2.5-pro"))
            .isEqualTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:generateContent")

        assertThat(LyricsTranslatorService.geminiEndpointForModel("  gemini-2.5-flash-lite  "))
            .isEqualTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-lite:generateContent")

        assertThat(LyricsTranslatorService.geminiEndpointForModel(""))
            .isEqualTo("https://generativelanguage.googleapis.com/v1beta/models/${LyricsTranslatorService.DEFAULT_GEMINI_MODEL}:generateContent")

        assertThat(LyricsTranslatorService.geminiEndpointForModel("gemini-2.5-flash/../../evil"))
            .isEqualTo("https://generativelanguage.googleapis.com/v1beta/models/${LyricsTranslatorService.DEFAULT_GEMINI_MODEL}:generateContent")
    }

    @Test
    fun `applyTranslationsToLyrics also populates plainTranslations when synced and plain both exist`() {
        val lyrics = Lyrics(
            synced = listOf(
                SyncedLine(time = 1000, line = "Hello world"),
                SyncedLine(time = 2000, line = "Goodbye")
            ),
            plain = listOf("Hello world", "", "Goodbye")
        )
        val updated = LyricsTranslatorService.applyTranslationsToLyrics(
            lyrics = lyrics,
            translated = mapOf(
                0 to TranslatedLyricLine(index = 0, romanization = null, translation = "Hola mundo"),
                1 to TranslatedLyricLine(index = 1, romanization = null, translation = "Adiós")
            ),
            entireLyricsHasKana = false,
            targetLanguageCode = "es"
        )

        assertThat(updated.synced?.map { it.translation }).containsExactly("Hola mundo", "Adiós").inOrder()
        assertThat(updated.plainTranslations).containsExactly("Hola mundo", null, "Adiós").inOrder()
    }

    @Test
    fun `buildGeminiRequestBody enforces multilingual translation and disables safety blocks`() {
        val body = LyricsTranslatorService.buildGeminiRequestBody(
            title = "Despacito Remix",
            artist = "Luis Fonsi",
            lines = listOf(0 to "Comin' over in my direction, qué rico"),
            targetLanguageCode = "es"
        )

        val json = JSONObject(body)
        val promptText = json.getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertThat(promptText).contains("TWO OR MORE languages")
        assertThat(json.has("safetySettings")).isTrue()
        assertThat(json.getJSONArray("safetySettings").length()).isEqualTo(4)
    }

    @Test
    fun `classifyScriptBucket separates single scripts and detects mixed-script lines`() {
        assertThat(LyricsTranslatorService.classifyScriptBucket("Hello world"))
            .isEqualTo(ScriptBucket.LATIN)
        assertThat(LyricsTranslatorService.classifyScriptBucket("夢ならばどれほどよかったでしょう"))
            .isEqualTo(ScriptBucket.JAPANESE)
        assertThat(LyricsTranslatorService.classifyScriptBucket("너를 사랑해"))
            .isEqualTo(ScriptBucket.KOREAN)
        assertThat(LyricsTranslatorService.classifyScriptBucket("君が好きだよ I love you"))
            .isEqualTo(ScriptBucket.MIXED)
        assertThat(LyricsTranslatorService.classifyScriptBucket("사랑해 (baby don't stop)"))
            .isEqualTo(ScriptBucket.MIXED)
    }

    @Test
    fun `splitIntoScriptSegments splits mixed lines while keeping Latin phrases intact`() {
        val segments = LyricsTranslatorService.splitIntoScriptSegments("사랑해 (baby don't stop)")

        val translatable = segments.filter { it.isTranslatable }
        assertThat(translatable).hasSize(2)
        assertThat(translatable[0].bucket).isEqualTo(ScriptBucket.KOREAN)
        assertThat(translatable[0].text.trim()).isEqualTo("사랑해")
        assertThat(translatable[1].bucket).isEqualTo(ScriptBucket.LATIN)
        assertThat(translatable[1].text.trim()).isEqualTo("baby don't stop")
    }

    @Test
    fun `romanizeMixedAware leaves Latin words untouched and inserts natural spacing`() {
        val rom = LyricsTranslatorService.romanizeMixedAware(
            text = "さようなら you",
            entireLyricsHasKana = true,
            targetLanguageCode = "es"
        )

        assertThat(rom).isNotNull()
        assertThat(rom).endsWith("you")
        assertThat(rom).doesNotContain("Sai")

        val mixedKorean = LyricsTranslatorService.romanizeMixedAware(
            text = "Check사랑해Baby",
            entireLyricsHasKana = false,
            targetLanguageCode = "es"
        )
        assertThat(mixedKorean).isEqualTo("Check saranghae Baby")
    }

    @Test
    fun `splitByClauseDelimiters and splitAtMiddleWordBoundary handle code-switched Latin lines`() {
        val clauses = LyricsTranslatorService.splitByClauseDelimiters("Dame tu mano, I will never go")
            .filter { it.isTranslatable }
            .map { it.text.trim() }
        assertThat(clauses).containsExactly("Dame tu mano", "I will never go").inOrder()

        val halves = LyricsTranslatorService.splitAtMiddleWordBoundary("Te quiero mucho my baby tonight")
        assertThat(halves).isEqualTo("Te quiero mucho" to "my baby tonight")
    }

    @Test
    fun `buildGeminiModelFallbackChain orders unique fallback models cleanly`() {
        assertThat(LyricsTranslatorService.buildGeminiModelFallbackChain("gemini-2.5-pro"))
            .containsExactly("gemini-2.5-pro", "gemini-2.5-flash-lite", "gemini-2.5-flash")
            .inOrder()
        assertThat(LyricsTranslatorService.buildGeminiModelFallbackChain("gemini-2.5-flash-lite"))
            .containsExactly("gemini-2.5-flash-lite", "gemini-2.5-flash")
            .inOrder()
    }

    @Test
    fun `parseClients5TranslateResponse and parseLingvaTranslateResponse extract text and detected lang`() {
        val clients5 = LyricsTranslatorService.parseClients5TranslateResponse("""[["Te quiero","en"]]""")
        assertThat(clients5.text).isEqualTo("Te quiero")
        assertThat(clients5.detectedSourceLang).isEqualTo("en")

        val lingva = LyricsTranslatorService.parseLingvaTranslateResponse(
            """{"translation":"Hola mundo","info":{"detectedSource":"en"}}"""
        )
        assertThat(lingva.text).isEqualTo("Hola mundo")
        assertThat(lingva.detectedSourceLang).isEqualTo("en")
    }

    @Test
    fun `latin exclusive token sets are strictly pairwise disjoint`() {
        val langs = LyricsTranslatorService.LATIN_EXCLUSIVE_TOKENS.keys.toList()
        for (i in langs.indices) {
            for (j in i + 1 until langs.size) {
                val langA = langs[i]
                val langB = langs[j]
                val setA = LyricsTranslatorService.LATIN_EXCLUSIVE_TOKENS.getValue(langA)
                val setB = LyricsTranslatorService.LATIN_EXCLUSIVE_TOKENS.getValue(langB)
                val overlap = setA.intersect(setB)
                assertThat(overlap).isEmpty()
            }
        }
    }

    @Test
    fun `filterLinesNeedingTranslation skips monolingual spanish lyrics when target is spanish`() {
        val lines = listOf(
            0 to "Cuando calienta el sol aquí en la playa",
            1 to "Siento tu cuerpo vibrar cerca de mí",
            2 to "Safaera",
            3 to "Ooh",
            4 to "Siempre contigo en mi corazón"
        )

        val result = LyricsTranslatorService.filterLinesNeedingTranslation(lines, "es")

        assertThat(result.linesToTranslate).isEmpty()
        assertThat(result.skippedTargetLanguageCount).isEqualTo(4)
    }

    @Test
    fun `filterLinesNeedingTranslation skips english lyrics with shared words when target is english`() {
        val lines = listOf(
            0 to "Baby don't hurt me, no more",
            1 to "I know you feel the same tonight",
            2 to "Hold my hand forever"
        )

        val result = LyricsTranslatorService.filterLinesNeedingTranslation(lines, "en")

        assertThat(result.linesToTranslate).isEmpty()
        assertThat(result.skippedTargetLanguageCount).isEqualTo(3)
    }

    @Test
    fun `filterLinesNeedingTranslation preserves foreign languages when target is spanish`() {
        val foreignLines = listOf(
            0 to "Você não sabe o quanto eu caminhei",
            1 to "Je t'aime toujours mon amour",
            2 to "Ich vermisse dich jede Nacht",
            3 to "Ti voglio bene davvero",
            4 to "I never meant to break your heart",
            5 to "夢ならばどれほどよかったでしょう",
            6 to "너를 사랑해",
            7 to "Привет, как дела"
        )

        val result = LyricsTranslatorService.filterLinesNeedingTranslation(foreignLines, "es")

        assertThat(result.linesToTranslate).containsExactlyElementsIn(foreignLines).inOrder()
        assertThat(result.skippedTargetLanguageCount).isEqualTo(0)
    }

    @Test
    fun `filterLinesNeedingTranslation skips only target lines in bilingual spanish and english lyrics`() {
        val bilingual = listOf(
            0 to "Cuando te miro a los ojos",
            1 to "Comin' over in my direction",
            2 to "Te quiero, baby don't go",
            3 to "Eres mi estrella en la noche",
            4 to "Never gonna let you down"
        )

        val result = LyricsTranslatorService.filterLinesNeedingTranslation(bilingual, "es")

        assertThat(result.linesToTranslate).containsExactly(
            1 to "Comin' over in my direction",
            2 to "Te quiero, baby don't go",
            4 to "Never gonna let you down"
        ).inOrder()
        assertThat(result.skippedTargetLanguageCount).isEqualTo(2)
    }

    @Test
    fun `filterLinesNeedingTranslation handles portuguese vs spanish and unknown latin languages safely`() {
        val ptLines = listOf(
            0 to "Eu não consigo viver sem você",
            1 to "Meu coração só chama por você"
        )
        assertThat(LyricsTranslatorService.filterLinesNeedingTranslation(ptLines, "pt").linesToTranslate)
            .isEmpty()
        assertThat(LyricsTranslatorService.filterLinesNeedingTranslation(ptLines, "es").linesToTranslate)
            .hasSize(2)

        val dutchLines = listOf(
            0 to "Ik hou van jou voor altijd",
            1 to "Blijf vanavond dicht bij mij"
        )
        assertThat(LyricsTranslatorService.filterLinesNeedingTranslation(dutchLines, "es").linesToTranslate)
            .hasSize(2)
    }

    @Test
    fun `filterLinesNeedingTranslation skips japanese lines including kanji when target is japanese`() {
        val jpMixed = listOf(
            0 to "夢ならばどれほどよかったでしょう",
            1 to "東京",
            2 to "君が好きだよ I love you"
        )

        val result = LyricsTranslatorService.filterLinesNeedingTranslation(
            lines = jpMixed,
            targetLanguageCode = "ja",
            entireLyricsHasKana = true
        )

        assertThat(result.linesToTranslate).containsExactly(2 to "君が好きだよ I love you")
        assertThat(result.skippedTargetLanguageCount).isEqualTo(2)
    }

    @Test
    fun `applyTranslationsToLyrics suppresses identical echoed translations`() {
        val lyrics = Lyrics(
            synced = listOf(
                SyncedLine(time = 1000, line = "Hola mundo"),
                SyncedLine(time = 2000, line = "Hello world")
            )
        )
        val updated = LyricsTranslatorService.applyTranslationsToLyrics(
            lyrics = lyrics,
            translated = mapOf(
                0 to TranslatedLyricLine(0, null, "Hola mundo"),
                1 to TranslatedLyricLine(1, null, "Hola mundo")
            ),
            entireLyricsHasKana = false,
            targetLanguageCode = "es"
        )

        assertThat(updated.synced!![0].translation).isNull()
        assertThat(updated.synced!![1].translation).isEqualTo("Hola mundo")
    }

    @Test
    fun `normalizedTextHash ignores timestamp rounding and synced vs plain format`() {
        val syncedMs = Lyrics(
            synced = listOf(
                SyncedLine(time = 12_128, line = "Hello world"),
                SyncedLine(time = 16_459, line = "Good night")
            ),
            plain = listOf("Hello world\nOld rom\nOld trans", "Good night")
        )
        val syncedCentis = Lyrics(
            synced = listOf(
                SyncedLine(time = 12_120, line = "Hello world"),
                SyncedLine(time = 16_450, line = "Good night")
            )
        )
        val plainOnly = Lyrics(plain = listOf("Hello world", "Good night"))

        val expected = LyricsTranslatorService.normalizedTextHash(syncedMs)
        assertThat(expected).isNotEmpty()
        assertThat(LyricsTranslatorService.normalizedTextHash(syncedCentis)).isEqualTo(expected)
        assertThat(LyricsTranslatorService.normalizedTextHash(plainOnly)).isEqualTo(expected)
    }

    @Test
    fun `findCachedTranslation recovers legacy schema, rounded timestamps, and changed songId`() = runTest {
        val filesDir = Files.createTempDirectory("fabiplayer-trans-cache").toFile()
        val cacheDir = File(filesDir, "lyrics_translations").apply { mkdirs() }
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val context = mockk<Context>(relaxed = true) {
            every { this@mockk.filesDir } returns filesDir
        }
        val service = LyricsTranslatorService(
            context = context,
            baseOkHttpClient = OkHttpClient(),
            json = json
        )

        val cachedLegacy = Lyrics(
            synced = listOf(
                SyncedLine(time = 12_128, line = "Hello world", translation = "Hola mundo"),
                SyncedLine(time = 16_459, line = "Good night", translation = "Buenas noches")
            ),
            plain = listOf("Hello world", "Good night"),
            plainTranslations = listOf("Hola mundo", "Buenas noches")
        )
        File(cacheDir, "oldSong99_es_v2_legacyfp_deadbeef.json").writeText(
            json.encodeToString(cachedLegacy)
        )

        val currentRoundedLyrics = Lyrics(
            synced = listOf(
                SyncedLine(time = 12_120, line = "Hello world"),
                SyncedLine(time = 16_450, line = "Good night")
            ),
            plain = listOf("Hello world", "Good night")
        )

        val recovered = service.findCachedTranslation(
            songId = "newSong42",
            targetLanguageCode = "es",
            lyrics = currentRoundedLyrics
        )

        assertThat(recovered).isNotNull()
        assertThat(recovered!!.synced!!.map { it.translation })
            .containsExactly("Hola mundo", "Buenas noches")
            .inOrder()
        assertThat(recovered.synced!!.map { it.time }).containsExactly(12_120, 16_450).inOrder()
    }
}
