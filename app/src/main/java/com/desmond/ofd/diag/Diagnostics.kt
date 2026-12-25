package com.desmond.ofd.diag

import com.desmond.ofd.BuildConfig
import com.desmond.ofd.http.withoutLocalAddress
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder

/**
 * The copy-pasteable failure report.
 *
 * Everything here is a plain value: these objects are retained inside download state for the
 * lifetime of a card, and they are built and rendered in unit tests, so they must not hold a
 * Context, a client, a lambda, or anything that touches `android.os.Build` / `android.net.Uri`
 * (both are unmocked stubs on the JVM). Callers pass in already-read values instead.
 *
 * Rendering ends with [withoutLocalAddress], which is what keeps the phone's own address out of
 * reports that users paste into public issues.
 */

/** Device facts worth having in a bug report. */
data class DeviceDiagnostics(
    val model: String,
    val marketName: String? = null,
    /** `ro.build.display.id`, e.g. `PLK110_16.0.9.400(CN01)`. */
    val firmwareVersion: String? = null,
    /** `ro.build.version.ota`. */
    val otaBuild: String? = null,
    /** `ro.build.version.oplusrom`, e.g. `V16.1.0`. */
    val colorOsVersion: String? = null,
    val ruiVersion: Int = 0,
    val androidRelease: String = "",
    val sdkInt: Int = 0,
    val region: String = "",
    val nvId: String? = null,
)

/** One backend's outcome, already reduced to text by the caller that owns the string resources. */
data class BackendDiagnostics(
    val label: String,
    val status: Status,
    val detail: String,
) {
    enum class Status { OK, FAIL }
}

/** Everything known at the end of a firmware check. */
data class CheckDiagnostics(
    val appVersion: String = BuildConfig.VERSION_NAME,
    val appVersionCode: Int = BuildConfig.VERSION_CODE,
    val device: DeviceDiagnostics,
    val backends: List<BackendDiagnostics>,
    val winner: String? = null,
)

/** A check, plus what was being downloaded when it failed. */
data class DownloadDiagnostics(
    val check: CheckDiagnostics,
    /** Backend plus CDN host — never a full URL. */
    val sourceLabel: String,
    val expectedSize: Long,
    val expectedMd5: String? = null,
    /** Already reduced by [redactSafUri]. */
    val targetLabel: String,
)

/**
 * Reduce a SAF document URI to its provider and file name. The middle of the path is the user's
 * own folder structure and has no diagnostic value.
 */
fun redactSafUri(uri: String): String {
    if (uri.isBlank()) return "(none)"
    val afterScheme = uri.substringAfter("://", missingDelimiterValue = uri)
    val authority = afterScheme.substringBefore('/')
    val decoded = runCatching { URLDecoder.decode(afterScheme, "UTF-8") }.getOrDefault(afterScheme)
    val name = decoded.substringAfterLast('/').substringAfterLast(':').ifBlank { "(unnamed)" }
    return if (authority.isBlank() || authority == decoded) name else "$authority/…/$name"
}

/** Host of a URL, for naming a download source without exposing a signed link. */
fun hostOf(url: String): String? = url.toHttpUrlOrNull()?.host

fun CheckDiagnostics.render(): String = buildString {
    appendLine("OPlus Firmware $appVersion ($appVersionCode) — check details")
    appendLine()
    appendDevice(device)
    appendLine()
    appendBackends(backends, winner)
}.let(::withoutLocalAddress)

fun DownloadDiagnostics.render(error: String): String = buildString {
    appendLine("OPlus Firmware ${check.appVersion} (${check.appVersionCode}) — download failure")
    appendLine()
    appendDevice(check.device)
    appendLine()
    appendBackends(check.backends, check.winner)
    appendLine()
    appendLine("Download")
    appendLine("  Source       $sourceLabel")
    appendLine("  Expected     $expectedSize bytes" + (expectedMd5?.let { ", md5 $it" } ?: ", no md5"))
    appendLine("  Target       $targetLabel")
    appendLine()
    appendLine("Error")
    error.trim().lines().forEach { appendLine("  $it") }
}.let(::withoutLocalAddress)

private fun StringBuilder.appendDevice(device: DeviceDiagnostics) {
    appendLine("Device")
    appendLine("  Model        ${device.model}${device.marketName?.let { "  ($it)" } ?: ""}")
    appendLine("  Firmware     ${device.firmwareVersion ?: "-"}")
    appendLine("  OTA build    ${device.otaBuild ?: "-"}")
    appendLine("  ColorOS      ${device.colorOsVersion ?: "-"}  (RUI ${device.ruiVersion})")
    appendLine("  Android      ${device.androidRelease} (SDK ${device.sdkInt})")
    appendLine("  Region       ${device.region}")
    appendLine("  NV id        ${device.nvId ?: "-"}")
}

private fun StringBuilder.appendBackends(backends: List<BackendDiagnostics>, winner: String?) {
    appendLine("Backends")
    val width = backends.maxOfOrNull { it.label.length } ?: 0
    backends.forEach {
        appendLine("  ${it.label.padEnd(width)}  ${it.status.name.padEnd(4)} ${it.detail}")
    }
    appendLine("  -> winner: ${winner ?: "none"}")
}
