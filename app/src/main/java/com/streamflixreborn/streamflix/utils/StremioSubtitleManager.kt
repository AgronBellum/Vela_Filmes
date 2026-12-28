package com.streamflixreborn.streamflix.utils

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.media3.common.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

object StremioSubtitleManager {
    private const val TAG = "StremioSubtitles"
    private val ADDON_BASE_URLS = listOf(
        "https://opensubtitlesv3-pro.dexter21767.com/eyJsYW5ncyI6WyJwb3J0dWd1ZXNlLWJyIl0sInNvdXJjZSI6ImFsbCIsImFpVHJhbnNsYXRlZCI6dHJ1ZSwiYXV0b0FkanVzdG1lbnQiOnRydWV9",
        "https://opensubtitles-v3.strem.io"
    )
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build()
    }

    suspend fun getExternalSubtitles(
        isSeries: Boolean,
        imdbId: String,
        season: Int = 1,
        episode: Int = 1
    ): List<StremioSubtitles.Subtitle> = withContext(Dispatchers.IO) {
        val cleanImdb = imdbId.trim().lowercase()
        val finalImdbId = if (cleanImdb.startsWith("tt")) cleanImdb else "tt$cleanImdb"
        val type = if (isSeries) "series" else "movie"
        val id = if (isSeries) "$finalImdbId:$season:$episode" else finalImdbId
        ADDON_BASE_URLS.map { baseUrl -> async { fetchFromAddon(baseUrl, type, id) } }.awaitAll()
            .flatten()
            .distinctBy { it.url }
            .sortedWith(compareBy({ portuguesePriority(it) }, { it.lang.orEmpty().lowercase() }))
    }

    private fun fetchFromAddon(baseUrl: String, type: String, id: String): List<StremioSubtitles.Subtitle> {
        val url = "$baseUrl/subtitles/$type/$id.json"
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "application/json")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val subtitles = JSONObject(response.body?.string() ?: return emptyList())
                    .optJSONArray("subtitles") ?: return emptyList()
                buildList {
                    for (i in 0 until subtitles.length()) {
                        val subtitle = subtitles.getJSONObject(i)
                        val subtitleUrl = subtitle.optString("url").trim()
                        if (subtitleUrl.isBlank() || !subtitleUrl.startsWith("http")) continue

                        val language = subtitle.optString("lang").trim()
                        val languageCode = subtitle.optString("lang_code").trim().lowercase()
                        add(StremioSubtitles.Subtitle(
                            id = subtitle.optString("id").ifBlank { subtitleUrl },
                            url = subtitleUrl,
                            lang = displayLanguage(languageCode, language, subtitle.optString("name")),
                            format = subtitleExtension(subtitleUrl, subtitle.optString("format")),
                            languageTag = toLanguageTag(languageCode, language)
                        ))
                    }
                }
            }
        }.getOrElse {
            Log.w(TAG, "Failed to load Stremio subtitles ($baseUrl): ${it.message}")
            emptyList()
        }
    }

    fun getMimeType(url: String, format: String? = null): String = when (subtitleExtension(url, format)) {
        "vtt" -> MimeTypes.TEXT_VTT
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        "ttml", "xml" -> MimeTypes.APPLICATION_TTML
        else -> MimeTypes.APPLICATION_SUBRIP
    }

    private fun toLanguageTag(languageCode: String, language: String): String {
        val normalizedCode = languageCode.lowercase().ifBlank {
            language.takeIf { it.matches(languageCodePattern) }?.lowercase().orEmpty()
        }
        return when {
            normalizedCode in brazilianLanguageCodes ||
                    language.contains("brazil", true) || language.contains("brasil", true) -> "pt-BR"
            normalizedCode in portugalLanguageCodes || language.contains("portugal", true) -> "pt-PT"
            normalizedCode in setOf("pt", "por") || language.contains("portugu", true) -> "pt"
            else -> languageCodeToTag[normalizedCode] ?: normalizedCode
        }.ifBlank { "und" }
    }

    private fun displayLanguage(languageCode: String, language: String, name: String): String = when (
        toLanguageTag(languageCode, language)
    ) {
        "pt-BR" -> "Portuguese (Brazil)"
        "pt-PT" -> "Portuguese (Portugal)"
        "pt" -> "Portuguese"
        else -> language.takeUnless { it.isBlank() || it.matches(languageCodePattern) }
            ?: name.takeUnless { it.isBlank() || it.matches(languageCodePattern) }
            ?: Locale.forLanguageTag(toLanguageTag(languageCode, language))
                .getDisplayLanguage(Locale.ENGLISH)
                .takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) }
            ?: "Unknown"
    }

    private fun subtitleExtension(url: String, declaredFormat: String? = null): String {
        val cleanUrl = url.substringBefore('?').substringBefore('#').lowercase().removeSuffix(".gz")
        return when {
            cleanUrl.endsWith(".vtt") -> "vtt"
            cleanUrl.endsWith(".ass") -> "ass"
            cleanUrl.endsWith(".ssa") -> "ssa"
            cleanUrl.endsWith(".ttml") -> "ttml"
            cleanUrl.endsWith(".xml") -> "xml"
            else -> declaredFormat.orEmpty().lowercase().removePrefix(".")
                .takeIf { it in supportedSubtitleExtensions }
                ?: "srt"
        }
    }

    private fun portuguesePriority(subtitle: StremioSubtitles.Subtitle): Int {
        val values = listOfNotNull(subtitle.lang, subtitle.id, subtitle.url).map { it.lowercase() }
        return when {
            values.any { it.contains("ai-translated") || it.contains("translated") || it.contains("translation") || it.contains(" ia") } -> 3
            values.any { it in brazilianLanguageCodes || it.contains("brazil") || it.contains("brasil") || it.contains("portuguese-br") || it.contains("portuguese br") } -> 0
            values.any { it in portugalLanguageCodes || it.contains("portugal") } -> 1
            values.any { it == "pt" || it == "por" || it.contains("portuguese") } -> 2
            values.any { it.contains("translated") || it.contains("translation") || it.contains(" ai") } -> 3
            else -> 4
        }
    }

    suspend fun downloadAndNormalize(
        context: Context,
        subtitleUrl: String,
        format: String? = null
    ): Uri = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(subtitleUrl).header("User-Agent", "Mozilla/5.0").build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw Exception("HTTP ${response.code}")
            val tempFile = File.createTempFile(
                "stremio-sub-",
                ".${subtitleExtension(subtitleUrl, format)}",
                context.cacheDir
            )
            val payload = response.body?.bytes() ?: throw Exception("Empty subtitle body")
            val isGzipUrl = subtitleUrl.substringBefore('?').substringBefore('#')
                .endsWith(".gz", ignoreCase = true)
            val isGzipPayload = payload.size >= 2 &&
                payload[0].toInt() and 0xFF == 0x1F && payload[1].toInt() and 0xFF == 0x8B
            val subtitleInput = if (isGzipUrl && isGzipPayload) {
                GZIPInputStream(ByteArrayInputStream(payload))
            } else {
                ByteArrayInputStream(payload)
            }
            subtitleInput.use { decodedInput ->
                FileOutputStream(tempFile).use { output -> decodedInput.copyTo(output) }
            }
            if (tempFile.length() == 0L) throw Exception("Empty subtitle file")
            if (tempFile.readText().trimStart().startsWith("<html", ignoreCase = true)) {
                throw Exception("Subtitle provider returned an HTML error page")
            }
            SubtitleEncoding.normalizeFile(tempFile).toUri()
        }
    }

    private val brazilianLanguageCodes = setOf("pt-br", "pt_br", "pb", "pob")
    private val portugalLanguageCodes = setOf("pt-pt", "pt_pt")
    private val supportedSubtitleExtensions = setOf("srt", "vtt", "ass", "ssa", "ttml", "xml")
    private val languageCodePattern = Regex("[a-z]{2,3}", RegexOption.IGNORE_CASE)
    private val languageCodeToTag = mapOf(
        "eng" to "en", "spa" to "es", "fre" to "fr", "fra" to "fr", "deu" to "de", "ger" to "de",
        "ita" to "it", "jpn" to "ja", "kor" to "ko", "chi" to "zh", "zho" to "zh", "rus" to "ru",
        "ara" to "ar", "hin" to "hi", "tur" to "tr", "nld" to "nl", "dut" to "nl", "pol" to "pl",
        "swe" to "sv", "dan" to "da", "nor" to "no", "fin" to "fi", "ces" to "cs", "cze" to "cs",
        "ron" to "ro", "rum" to "ro", "hun" to "hu", "ell" to "el", "gre" to "el", "heb" to "he",
        "ukr" to "uk", "bul" to "bg", "hrv" to "hr", "srp" to "sr", "vie" to "vi", "ind" to "id",
        "tha" to "th", "mal" to "ms"
    )
}
