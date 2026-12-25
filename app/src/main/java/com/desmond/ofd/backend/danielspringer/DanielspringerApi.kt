package com.desmond.ofd.backend.danielspringer

import com.desmond.ofd.backend.VersionResolver
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.http.BROWSER_USER_AGENT
import com.desmond.ofd.http.await
import com.desmond.ofd.http.withoutLocalAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** One entry from `GET /api/ota.php`. */
@Serializable
data class DanielspringerRelease(
    val id: String = "",
    val device: String = "",
    /** Site region label, e.g. `CN`, `EU`, `GLO` or `TW`; see [SaleRegion]. */
    val region: String = "",
    /** Bare model code, e.g. `CPH2797`, without the region suffix some phones' names carry. */
    val model: String = "",
    /** Comparable display version, e.g. `PLK110_16.0.9.400(CN01)`. */
    val version: String = "",
    @SerialName("ota_version") val otaVersion: String = "",
    @SerialName("security_patch") val securityPatch: String? = null,
    /**
     * Unresolved source URL from the site's catalog — in practice an OPPO `/downloadCheck` gate.
     * The API does not resolve redirects or mint temporary links.
     */
    @SerialName("source_url") val sourceUrl: String = "",
    @SerialName("size") val sizeBytes: Long? = null,
    val md5: String? = null,
    @SerialName("is_latest") val isLatest: Boolean = false,
)

@Serializable
private data class DanielspringerApiResponse(
    val count: Int = 0,
    val releases: List<DanielspringerRelease> = emptyList(),
)

/** Outcome of an API query. */
sealed interface DanielspringerApiResult {
    data class Found(val release: DanielspringerRelease) : DanielspringerApiResult

    /** The catalogue has the model, but only for other regions, whose builds must not stand in. */
    data class OtherRegionsOnly(val detail: String) : DanielspringerApiResult

    /** The site answered, but with nothing the app can use. */
    data class Unusable(val detail: String) : DanielspringerApiResult

    /** The site did not answer, or asks the app to stay away. */
    data class Unreachable(val detail: String) : DanielspringerApiResult
}

/**
 * Read-only client for danielspringer's public OTA API: a plain cacheable GET keyed by the model
 * code the app already has. It is the access path the site documents for apps and scripts.
 */
internal class DanielspringerApi(
    private val httpClient: OkHttpClient = defaultClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private class CachedResponse(val etag: String, val body: String)

    /** ETag cache, so repeated checks cost the server a 304 rather than a rebuild. */
    private val cache = ConcurrentHashMap<String, CachedResponse>()

    /**
     * Newest release of [model] for [region]. Queried by model alone, so that a model listed only
     * for other regions can be told from one that is not listed at all.
     */
    suspend fun latest(model: String, region: SaleRegion): DanielspringerApiResult {
        if (model.isBlank()) return DanielspringerApiResult.Unusable("no model code to look up")
        val path = "/api/ota.php?model=${enc(model)}&latest=1"
        val body = when (val fetched = fetch(path)) {
            is Fetched.Body -> fetched.text
            is Fetched.Failed -> return fetched.result
        }
        val parsed = runCatching { json.decodeFromString<DanielspringerApiResponse>(body) }.getOrNull()
            ?: return DanielspringerApiResult.Unusable("API response was not valid JSON")
        val releases = parsed.releases.filter {
            it.model.equals(model.trim(), ignoreCase = true) && it.version.isNotBlank() && it.sourceUrl.isNotBlank()
        }
        if (releases.isEmpty()) {
            return DanielspringerApiResult.Unusable("$model is not in the danielspringer catalog")
        }
        val forRegion = releases.filter { it.region.equals(region.code, ignoreCase = true) }
        if (forRegion.isEmpty()) {
            val listed = releases.map { it.region }.distinct().joinToString()
            return DanielspringerApiResult.OtherRegionsOnly(
                "$model is in the danielspringer catalog for $listed, but not for ${region.code}",
            )
        }
        return DanielspringerApiResult.Found(
            forRegion.maxWith { a, b -> VersionResolver.compare(a.version, b.version) },
        )
    }

    private sealed interface Fetched {
        data class Body(val text: String) : Fetched
        data class Failed(val result: DanielspringerApiResult) : Fetched
    }

    private suspend fun fetch(path: String): Fetched = withContext(Dispatchers.IO) {
        val cached = cache[path]
        val builder = Request.Builder()
            .url(baseUrl + path)
            .header("User-Agent", BROWSER_USER_AGENT)
            .header("Accept", "application/json")
        cached?.let { builder.header("If-None-Match", it.etag) }
        try {
            httpClient.newCall(builder.build()).await().use { resp ->
                when {
                    // A 304 has no body, so the saved answer is the one to use.
                    resp.code == 304 -> cached
                        ?.let { Fetched.Body(it.body) }
                        ?: Fetched.Failed(DanielspringerApiResult.Unusable("304 with nothing cached"))

                    resp.code in setOf(401, 403, 408, 429) || resp.code in 500..599 -> Fetched.Failed(
                        DanielspringerApiResult.Unreachable("site unavailable (HTTP ${resp.code})"),
                    )

                    resp.isSuccessful -> {
                        val text = resp.body.string()
                        if (text.isBlank()) {
                            Fetched.Failed(DanielspringerApiResult.Unusable("API returned an empty body"))
                        } else {
                            val etag = resp.header("ETag")
                            if (etag != null) cache[path] = CachedResponse(etag, text) else cache.remove(path)
                            Fetched.Body(text)
                        }
                    }

                    else -> Fetched.Failed(
                        DanielspringerApiResult.Unusable("API returned HTTP ${resp.code}"),
                    )
                }
            }
        } catch (e: IOException) {
            Fetched.Failed(
                DanielspringerApiResult.Unreachable(
                    withoutLocalAddress(e.message ?: e::class.simpleName ?: "could not reach the site"),
                ),
            )
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        const val DEFAULT_BASE_URL = "https://roms.danielspringer.at"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
