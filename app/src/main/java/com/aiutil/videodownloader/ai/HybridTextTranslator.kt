package com.aiutil.videodownloader.ai

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 일본어(ja) · 중국어(zh) · 영어(en) → 한국어(ko) 전용 하이브리드 번역기.
 * - 기본: 완전 무료 · 무제한 Google ML Kit 온디바이스 번역 (병렬 처리)
 * - 선택: Gemini API 키가 설정되어 있으면 문맥 배치 번역을 우선 시도하고, 429 한도 초과/오류 시 즉시 ML Kit으로 자동 폴백
 */
class HybridTextTranslator {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val cache = ConcurrentHashMap<String, String>()
    private val translatorLock = Mutex()
    private val translators = HashMap<String, Translator>()
    private val translatorCallLocks = ConcurrentHashMap<String, Mutex>()
    private val languageIdentifier by lazy { LanguageIdentification.getClient() }
    private val mlKitLimiter = Semaphore(4)

    @Volatile
    private var preferredEndpointIndex: Int = 0

    @Volatile
    private var geminiCooldownUntilMs: Long = 0L

    private val failedEndpointUntilMs = ConcurrentHashMap<Int, Long>()

    data class LineInput(
        val text: String,
        val langHint: String = "",
    )

    suspend fun detectSourceLanguage(text: String): String {
        val sample = text.trim().take(120)
        if (sample.isEmpty()) return ""
        val mlDetected = runCatching {
            val tag = languageIdentifier.identifyLanguage(sample).await()
            LanguageFilter.normalizeLangCode(tag)
        }.getOrDefault("")
        if (mlDetected.isNotEmpty()) return mlDetected
        return LanguageFilter.inferLangFromUnicode(sample)
    }

    suspend fun translateBatch(
        inputs: List<LineInput>,
        geminiApiKey: String = "",
    ): List<String> = withContext(Dispatchers.IO) {
        if (inputs.isEmpty()) return@withContext emptyList()

        val results = MutableList(inputs.size) { "" }
        val pendingIndices = ArrayList<Int>()
        val resolvedLangs = ArrayList<String>(inputs.size)

        for (i in inputs.indices) {
            val clean = inputs[i].text.trim()
            if (clean.isEmpty()) {
                resolvedLangs.add("")
                continue
            }
            val lang = LanguageFilter.normalizeLangCode(inputs[i].langHint).ifEmpty {
                detectSourceLanguage(clean)
            }
            resolvedLangs.add(lang)

            if (!LanguageFilter.isAllowedSourceLanguage(lang)) {
                results[i] = clean
                continue
            }

            val cached = cache["$lang:$clean"]
            if (cached != null) {
                results[i] = cached
            } else {
                pendingIndices.add(i)
            }
        }

        if (pendingIndices.isEmpty()) return@withContext results

        // 1순위: Gemini API 키가 있고 429 쿨다운 중이 아니면 30줄씩 배치 문맥 번역 시도
        val cleanKey = geminiApiKey.trim()
        val now = System.currentTimeMillis()
        if (cleanKey.isNotEmpty() && now >= geminiCooldownUntilMs) {
            val remaining = ArrayList<Int>()
            for (chunk in pendingIndices.chunked(30)) {
                if (System.currentTimeMillis() < geminiCooldownUntilMs) {
                    remaining.addAll(chunk)
                    continue
                }
                val batchTexts = chunk.map { inputs[it].text.trim() }
                val translated = translateWithGemini(batchTexts, cleanKey)
                if (translated.size == batchTexts.size) {
                    chunk.forEachIndexed { idx, origPos ->
                        val orig = inputs[origPos].text.trim()
                        val tr = translated[idx].ifBlank { orig }
                        cache["${resolvedLangs[origPos]}:$orig"] = tr
                        results[origPos] = tr
                    }
                } else {
                    remaining.addAll(chunk)
                }
            }
            if (remaining.isEmpty()) return@withContext results
            translateWithWebThenMlKit(inputs, resolvedLangs, remaining, results)
            return@withContext results
        }

        // 2순위(기본): 무료 구글 웹 배치 번역 우선 -> 오프라인/실패 시 ML Kit 온디바이스 병렬 번역
        translateWithWebThenMlKit(inputs, resolvedLangs, pendingIndices, results)
        results
    }

    private suspend fun translateWithWebThenMlKit(
        inputs: List<LineInput>,
        resolvedLangs: List<String>,
        indices: List<Int>,
        results: MutableList<String>,
    ) {
        val remaining = ArrayList<Int>()
        for (chunk in indices.chunked(12)) {
            val chunkTexts = chunk.map { inputs[it].text.trim() }
            val chunkLang = chunk.firstNotNullOfOrNull { idx ->
                resolvedLangs[idx].takeIf { LanguageFilter.isAllowedSourceLanguage(it) }
            } ?: "auto"
            val webTranslated = translateBatchWithWeb(chunkTexts, chunkLang)
            if (webTranslated.size == chunkTexts.size) {
                chunk.forEachIndexed { i, origPos ->
                    val orig = inputs[origPos].text.trim()
                    val tr = webTranslated[i].ifBlank { orig }
                    cache["${resolvedLangs[origPos]}:$orig"] = tr
                    results[origPos] = tr
                }
            } else {
                remaining.addAll(chunk)
            }
        }
        if (remaining.isNotEmpty()) {
            translateWithMlKitParallel(inputs, resolvedLangs, remaining, results)
        }
    }

    private fun translateBatchWithWeb(lines: List<String>, sourceLangCode: String): List<String> {
        if (lines.isEmpty()) return emptyList()
        if (lines.size == 1) {
            val single = translateSingleWeb(lines[0], sourceLangCode)
            return if (single != null) listOf(single) else emptyList()
        }
        val delimiter = "\n§§§\n"
        val joined = lines.joinToString(delimiter)
        val translatedJoined = translateSingleWeb(joined, sourceLangCode) ?: return emptyList()
        val split = translatedJoined.split(Regex("""\s*§§§\s*"""))
        return if (split.size == lines.size) split.map { it.trim() } else emptyList()
    }

    private fun translateSingleWeb(text: String, sourceLangCode: String): String? = runCatching {
        val sl = when (LanguageFilter.normalizeLangCode(sourceLangCode)) {
            "ja" -> "ja"
            "zh" -> "zh-CN"
            "en" -> "en"
            else -> "auto"
        }
        val url =
            "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=ko&dt=t&q=${
                URLEncoder.encode(text, "UTF-8")
            }"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string() ?: return@use null
            val root = JSONArray(body)
            val segments = root.optJSONArray(0) ?: return@use null
            buildString {
                for (i in 0 until segments.length()) {
                    append(segments.optJSONArray(i)?.optString(0).orEmpty())
                }
            }.trim().ifBlank { null }
        }
    }.getOrNull()

    private suspend fun translateWithMlKitParallel(
        inputs: List<LineInput>,
        resolvedLangs: List<String>,
        indices: List<Int>,
        results: MutableList<String>,
    ) = coroutineScope {
        indices.map { idx ->
            async(Dispatchers.IO) {
                mlKitLimiter.withPermit {
                    val orig = inputs[idx].text.trim()
                    val lang = resolvedLangs[idx]
                    val tr = translateSingleMlKit(orig, lang) ?: orig
                    cache["$lang:$orig"] = tr
                    results[idx] = tr
                }
            }
        }.awaitAll()
    }

    private suspend fun translateSingleMlKit(text: String, sourceLangCode: String): String? {
        val src = when (LanguageFilter.normalizeLangCode(sourceLangCode)) {
            "ja" -> TranslateLanguage.JAPANESE
            "zh" -> TranslateLanguage.CHINESE
            "en" -> TranslateLanguage.ENGLISH
            else -> return null
        }
        val callMutex = translatorCallLocks.getOrPut("$src->ko") { Mutex() }
        return callMutex.withLock {
            runCatching {
                val translator = getOrCreateTranslator(src, TranslateLanguage.KOREAN)
                val conditions = DownloadConditions.Builder().build()
                var downloaded = runCatching { translator.downloadModelIfNeeded(conditions).await() }.isSuccess
                if (!downloaded) {
                    downloaded = runCatching { translator.downloadModelIfNeeded(conditions).await() }.isSuccess
                }
                if (!downloaded) return@runCatching null
                translator.translate(text).await()
            }.getOrNull()
        }
    }

    private suspend fun getOrCreateTranslator(src: String, dst: String): Translator {
        val key = "$src->$dst"
        return translatorLock.withLock {
            translators.getOrPut(key) {
                val options = TranslatorOptions.Builder()
                    .setSourceLanguage(src)
                    .setTargetLanguage(dst)
                    .build()
                Translation.getClient(options)
            }
        }
    }

    private fun translateWithGemini(lines: List<String>, apiKey: String): List<String> {
        if (lines.isEmpty()) return emptyList()
        return runCatching {
            val indexedInput = buildJsonArray {
                lines.forEach { add(JsonPrimitive(it)) }
            }.toString()

            val prompt = """
                Translate the following JSON array of video subtitle lines (Japanese, Chinese, or English) naturally into Korean ("ko").
                Keep line breaks inside each subtitle if appropriate.
                Return ONLY a JSON array of translated Korean strings with the exact same length (${lines.size}) and order.
                Input:
                $indexedInput
            """.trimIndent()

            val bodyJson = buildJsonObject {
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", prompt) })
                        })
                    })
                })
                put("generationConfig", buildJsonObject {
                    put("responseMimeType", "application/json")
                    put("temperature", 0.2)
                })
            }.toString()

            val payload = callGeminiWithCache(bodyJson, apiKey) ?: return@runCatching emptyList()
            val start = payload.indexOf('[')
            val end = payload.lastIndexOf(']')
            if (start < 0 || end <= start) return@runCatching emptyList()
            val arr = json.parseToJsonElement(payload.substring(start, end + 1)).jsonArray
            arr.map { it.jsonPrimitive.content }
        }.getOrDefault(emptyList())
    }

    private fun callGeminiWithCache(bodyJson: String, apiKey: String): String? {
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val endpoints = listOf(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=$encodedKey",
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:generateContent?key=$encodedKey",
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$encodedKey",
        )
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val now = System.currentTimeMillis()
        val ordered = (listOf(preferredEndpointIndex) + endpoints.indices).distinct()

        for (idx in ordered) {
            val skipUntil = failedEndpointUntilMs[idx] ?: 0L
            if (now < skipUntil) continue

            val req = Request.Builder()
                .url(endpoints[idx])
                .header("x-goog-api-key", apiKey)
                .post(bodyJson.toRequestBody(mediaType))
                .build()

            val text = runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 429) {
                        // 할당량 초과 시 60초간 Gemini를 쉬고 즉시 ML Kit 무료 번역으로 폴백
                        geminiCooldownUntilMs = System.currentTimeMillis() + 60_000L
                        return null
                    }
                    if (resp.code == 403 || resp.code == 404) {
                        failedEndpointUntilMs[idx] = System.currentTimeMillis() + 600_000L
                        return@use null
                    }
                    if (!resp.isSuccessful) return@use null
                    val raw = resp.body?.string() ?: return@use null
                    extractGeminiText(raw)
                }
            }.getOrNull()

            if (!text.isNullOrBlank()) {
                preferredEndpointIndex = idx
                return text
            }
        }
        return null
    }

    private fun extractGeminiText(responseBody: String): String? = runCatching {
        val root = json.parseToJsonElement(responseBody).jsonObject
        val candidates = root["candidates"] as? JsonArray ?: return null
        val first = candidates.firstOrNull() as? JsonObject ?: return null
        val content = first["content"] as? JsonObject ?: return null
        val parts = content["parts"] as? JsonArray ?: return null
        parts.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
    }.getOrNull()

    fun close() {
        translators.values.forEach { runCatching { it.close() } }
        translators.clear()
        runCatching { languageIdentifier.close() }
    }
}
