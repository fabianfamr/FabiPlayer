package com.fabian.player.data.network.lyrics

import com.fabian.player.data.model.Lyrics
import com.fabian.player.data.model.SyncedLine
import com.fabian.player.utils.MultiLangRomanizer
import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.jupiter.api.Test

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
    fun `romanizeMixedAware leaves Latin words untouched in mixed-script lines`() {
        val rom = LyricsTranslatorService.romanizeMixedAware(
            text = "さようなら you",
            entireLyricsHasKana = true,
            targetLanguageCode = "es"
        )

        assertThat(rom).isNotNull()
        assertThat(rom).endsWith("you")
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
}
