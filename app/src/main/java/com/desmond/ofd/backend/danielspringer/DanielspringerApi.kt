package com.desmond.ofd.backend.danielspringer

import com.desmond.ofd.backend.VersionResolver
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.http.BROWSER_USER_AGENT
import com.desmond.ofd.http.RequestTrouble
import com.desmond.ofd.http.await
import com.desmond.ofd.http.isTransient
import com.desmond.ofd.http.toTrouble
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** One entry from `GET /api/ota.php`. Only the fields without a default are needed for an offer. */
@Serializable
data class DanielspringerRelease(
    /** Site region label, e.g. `CN`, `EU`, `GLO` or `TW`; see [SaleRegion]. */
    val region: String,
    /** Bare model code, e.g. `CPH2797`, without the region suffix some phones' names carry. */
    val model: String,
    /** Comparable display version, e.g. `PLK110_16.0.9.400(CN01)`. */
    val version: String,
    @SerialName("ota_version") val otaVersion: String? = null,
    /** When the vendor made the build, e.g. `2026-11-25T05:53:00`, so later ones sort higher as text. */
    @SerialName("build_timestamp") val buildTimestamp: String? = null,
    @SerialName("security_patch") val securityPatch: String? = null,
    /**
     * Unresolved source URL from the site's catalog — in practice an OPPO `/downloadCheck` gate, or
     * a direct link for a few builds. The API does not resolve redirects or mint temporary links.
     */
    @SerialName("source_url") val sourceUrl: String,
    @SerialName("size") val sizeBytes: Long? = null,
    val md5: String? = null,
)

/** The entries are read one by one, so that a malformed one costs only itself. */
@Serializable
private data class DanielspringerApiResponse(val releases: List<JsonElement>)

/** The newest build the catalog has for a phone, or why there is none. */
sealed interface DanielspringerApiResult {
    data class Found(val release: DanielspringerRelease) : DanielspringerApiResult
    data class Failed(val reason: DanielspringerLookup.Failed) : DanielspringerApiResult
}

/**
 * Read-only client for danielspringer's public OTA API: a plain cacheable GET keyed by the model
 * code the app already has. It is the access path the site documents for apps and scripts.
 */
internal class DanielspringerApi(
    private val httpClient: OkHttpClient = defaultClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val pause: suspend (Duration) -> Unit = { delay(it) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The last answer for one model. The site lets the app use it for [lifetimeMillis] without
     * asking again, and after that for as long as it confirms the [etag].
     */
    private class SavedAnswer(
        val answer: Fetched.Entries,
        val etag: String?,
        val savedAt: Long,
        val lifetimeMillis: Long,
    )

    private val cache = ConcurrentHashMap<String, SavedAnswer>()

    /**
     * The site's last 403 or 429. It is meant for the phone's address and so holds for every model.
     * For [lifetimeMillis] the app repeats it instead of asking again.
     */
    private class Refusal(val answer: Fetched.Failed, val savedAt: Long, val lifetimeMillis: Long)

    @Volatile private var refusal: Refusal? = null

    /** Whether something saved at [savedAt] still holds. A clock that was set back ends it rather than prolong it. */
    private fun isCurrent(savedAt: Long, lifetimeMillis: Long): Boolean = now() - savedAt in 0 until lifetimeMillis

    /**
     * Newest release of [model] for exactly [region]. Every build of the model is asked for. The
     * site's own `latest` filter keeps one build for each device label and region, and a label can
     * cover several models, so it hides those whose sibling has the newest build.
     */
    suspend fun latest(model: String, region: SaleRegion): DanielspringerApiResult = withContext(Dispatchers.IO) {
        val code = model.trim()
        // Without a model the site would answer with its whole catalog.
        if (code.isEmpty()) return@withContext DanielspringerApiResult.Failed(DanielspringerLookup.ModelNotListed)
        when (val fetched = fetch("/api/ota.php?model=${enc(code)}")) {
            is Fetched.Entries -> newest(fetched.entries, code, region)
            is Fetched.Failed -> DanielspringerApiResult.Failed(fetched.reason)
        }
    }

    private fun newest(entries: List<JsonElement>, model: String, region: SaleRegion): DanielspringerApiResult {
        val readable = entries.mapNotNull(::parseEntry)
        val releases = readable.filter { it.model.equals(model, ignoreCase = true) }
        val best = releases.filter { it.region == region.code }.maxWithOrNull(OLDEST_FIRST)
        if (best != null) return DanielspringerApiResult.Found(best)
        return DanielspringerApiResult.Failed(
            when {
                // The build for this phone may be among those that could not be read.
                readable.size < entries.size -> DanielspringerLookup.UnreadableAnswer(
                    "${entries.size - readable.size} of ${entries.size} entries unreadable",
                )
                releases.isEmpty() -> DanielspringerLookup.ModelNotListed
                else -> DanielspringerLookup.OtherRegionsOnly(releases.map { SaleRegion(it.region) }.distinct())
            },
        )
    }

    /** Null when the entry lacks something that an offer needs, or has a value that the app cannot read. */
    private fun parseEntry(entry: JsonElement): DanielspringerRelease? =
        runCatching { json.decodeFromJsonElement<DanielspringerRelease>(entry) }.getOrNull()
            ?.takeIf { listOf(it.model, it.region, it.version, it.sourceUrl).none(String::isBlank) }

    private sealed interface Fetched {
        class Entries(val entries: List<JsonElement>) : Fetched

        /** [retryPause] is the wait before asking again, or null when the app must not. */
        class Failed(val reason: DanielspringerLookup.Failed, val retryPause: Duration? = null) : Fetched
    }

    /**
     * What the site said last while that still holds, else a new answer. Trouble that may pass gets a
     * second attempt.
     */
    private suspend fun fetch(path: String): Fetched {
        cache[path]?.let { if (isCurrent(it.savedAt, it.lifetimeMillis)) return it.answer }
        refusal?.let { if (isCurrent(it.savedAt, it.lifetimeMillis)) return it.answer }
        // Dropped for good, because a clock that is set back could make it hold again.
        refusal = null
        val first = fetchOnce(path)
        pause((first as? Fetched.Failed)?.retryPause ?: return first)
        return fetchOnce(path)
    }

    private suspend fun fetchOnce(path: String): Fetched {
        val saved = cache[path]
        val builder = Request.Builder()
            .url(baseUrl + path)
            .header("User-Agent", BROWSER_USER_AGENT)
            .header("Accept", "application/json")
        saved?.etag?.let { builder.header("If-None-Match", it) }
        return try {
            httpClient.newCall(builder.build()).await().use { resp ->
                when {
                    // A 304 has no body, so the saved answer is the one to use.
                    resp.code == 304 && saved != null -> save(path, saved.answer, saved.etag, resp)

                    resp.isSuccessful -> {
                        val answer = parseAnswer(resp.body.string())
                        // The site marks the tag of a compressed answer as weak, but confirms only
                        // the tag without the mark.
                        if (answer != null) save(path, answer, resp.header("ETag")?.removePrefix("W/"), resp)
                        else Fetched.Failed(DanielspringerLookup.UnreadableAnswer("not the documented JSON"))
                    }

                    else -> {
                        val trouble = resp.toTrouble()
                        // OkHttp repeats a 408, and a 503 that allows it, at once by itself. That was the retry.
                        val wait = if (resp.priorResponse?.code in setOf(408, 503)) null else retryPause(trouble)
                        val failed = Fetched.Failed(DanielspringerLookup.RequestFailed(trouble), wait)
                        if (resp.code == 403 || resp.code == 429) {
                            val silence = minOf(trouble.retryAfterSeconds?.seconds ?: USUAL_SILENCE, LONGEST_SILENCE)
                            refusal = Refusal(failed, savedAt = now(), lifetimeMillis = silence.inWholeMilliseconds)
                        }
                        failed
                    }
                }
            }
        } catch (e: IOException) {
            val trouble = e.toTrouble()
            Fetched.Failed(DanielspringerLookup.RequestFailed(trouble), retryPause(trouble))
        }
    }

    private fun parseAnswer(body: String): Fetched.Entries? =
        runCatching { json.decodeFromString<DanielspringerApiResponse>(body) }.getOrNull()
            ?.let { Fetched.Entries(it.releases) }

    private fun save(path: String, answer: Fetched.Entries, etag: String?, resp: Response): Fetched {
        val lifetimeSeconds = resp.cacheControl.maxAgeSeconds.coerceAtLeast(0)
        cache[path] = SavedAnswer(answer, etag, savedAt = now(), lifetimeMillis = lifetimeSeconds * 1000L)
        return answer
    }

    /**
     * The wait before asking again, or null when the trouble will not pass within the time a check
     * may take. A 403 or 429 is final: the site answers persistence by blocking the phone's address.
     */
    private fun retryPause(trouble: RequestTrouble): Duration? {
        val http = trouble as? RequestTrouble.Http
        if (!trouble.isTransient || http?.code == 429) return null
        val asked = http?.retryAfterSeconds?.seconds ?: return RETRY_PAUSE
        return maxOf(RETRY_PAUSE, asked).takeIf { it <= MAX_RETRY_PAUSE }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        const val DEFAULT_BASE_URL = "https://roms.danielspringer.at"

        private val OLDEST_FIRST =
            Comparator<DanielspringerRelease> { a, b -> VersionResolver.compare(a.version, b.version) }
                .thenBy { it.buildTimestamp }

        private val RETRY_PAUSE = 2.seconds
        private val MAX_RETRY_PAUSE = 10.seconds

        /** How long a refusal holds when the site names no time, and at most. */
        private val USUAL_SILENCE = 5.minutes
        private val LONGEST_SILENCE = 1.hours

        /** The limit is on the whole call, because the other backends' results wait for both attempts. */
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
