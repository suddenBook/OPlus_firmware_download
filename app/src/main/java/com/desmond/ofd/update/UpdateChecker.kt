package com.desmond.ofd.update

import com.desmond.ofd.http.RequestTrouble
import com.desmond.ofd.http.await
import com.desmond.ofd.http.toTrouble
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Polls the GitHub Releases API for the upstream repository and compares the latest tag
 * with the version of the app.
 *
 * Uses its own [OkHttpClient] (separate from the firmware downloader's high-concurrency
 * client) — small timeouts, no special interceptors.
 */
class UpdateChecker(private val client: OkHttpClient = defaultClient()) {

    private val json: Json = Json { ignoreUnknownKeys = true }

    sealed interface Result {
        data class UpToDate(val current: String) : Result
        data class Newer(
            val latestTag: String,
            val htmlUrl: String,
            val notes: String?,
        ) : Result

        /**
         * GitHub answers only so many questions from one address in an hour. [resetAt] is when it
         * answers again, in seconds since 1970, if it says so.
         */
        data class RateLimited(val resetAt: Long?) : Result

        /** [trouble] is null when GitHub's answer could not be read. */
        data class Failed(val trouble: RequestTrouble?) : Result
    }

    suspend fun check(currentVersion: String): Result = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(LATEST_RELEASE_URL)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()
            client.newCall(req).await().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext rateLimit(resp) ?: Result.Failed(resp.toTrouble())
                }
                val release = json.decodeFromString<GitHubRelease>(resp.body.string())
                if (release.draft || release.prerelease) {
                    return@withContext Result.UpToDate(currentVersion)
                }
                val latest = release.tagName.removePrefix("v")
                if (compareVersions(latest, currentVersion) > 0) {
                    Result.Newer(
                        latestTag = latest,
                        htmlUrl = release.htmlUrl,
                        notes = release.body?.takeIf { it.isNotBlank() } ?: release.name,
                    )
                } else {
                    Result.UpToDate(currentVersion)
                }
            }
        }.getOrElse { t ->
            if (t is CancellationException) throw t
            Result.Failed((t as? IOException)?.toTrouble())
        }
    }

    /** Null when GitHub refused for another reason, which it also does with 403. */
    private fun rateLimit(resp: Response): Result.RateLimited? {
        if (resp.code != 403 && resp.code != 429) return null
        val pause = resp.toTrouble().retryAfterSeconds
        val isUsedUp = resp.header("X-RateLimit-Remaining") == "0"
        return when {
            isUsedUp -> Result.RateLimited(resp.header("X-RateLimit-Reset")?.toLongOrNull())
            pause != null -> Result.RateLimited(System.currentTimeMillis() / 1000 + pause)
            resp.code == 429 -> Result.RateLimited(resetAt = null)
            else -> null
        }
    }

    /** Compares versions such as "1.10" and "1.2.0". A preview such as "1.7.0-rc1" comes before its release. */
    private fun compareVersions(a: String, b: String): Int {
        val byNumber = compareParts(a.substringBefore('-'), b.substringBefore('-'))
        if (byNumber != 0) return byNumber
        val previewA = a.substringAfter('-', missingDelimiterValue = "")
        val previewB = b.substringAfter('-', missingDelimiterValue = "")
        return when {
            previewA == previewB -> 0
            previewA.isEmpty() -> 1
            previewB.isEmpty() -> -1
            else -> compareParts(previewA, previewB)
        }
    }

    /** Number by number. Parts that are not numbers are compared as text, and missing ones count as 0. */
    private fun compareParts(a: String, b: String): Int {
        val left = a.split('.', '-')
        val right = b.split('.', '-')
        for (i in 0 until maxOf(left.size, right.size)) {
            val l = left.getOrElse(i) { "0" }
            val r = right.getOrElse(i) { "0" }
            val li = l.toIntOrNull()
            val ri = r.toIntOrNull()
            val order = if (li != null && ri != null) li.compareTo(ri) else l.compareTo(r)
            if (order != 0) return order
        }
        return 0
    }

    @Serializable
    private data class GitHubRelease(
        @SerialName("tag_name") val tagName: String,
        @SerialName("html_url") val htmlUrl: String,
        val name: String? = null,
        val body: String? = null,
        val prerelease: Boolean = false,
        val draft: Boolean = false,
    )

    private companion object {
        const val LATEST_RELEASE_URL =
            "https://api.github.com/repos/suddenBook/OPlus_firmware_download/releases/latest"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
