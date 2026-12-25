package com.desmond.ofd.diag

import com.desmond.ofd.BuildConfig
import com.desmond.ofd.http.withoutLocalAddress
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The copy-pasteable failure report.
 *
 * Everything here is a plain value: these objects are retained inside download state for the
 * lifetime of a card, and they are built and rendered in unit tests, so they must not hold a
 * Context, a client, a lambda, or anything that touches `android.os.Build` / `android.net.Uri`
 * (both are unmocked stubs on the JVM). Callers pass in already-read values instead.
 *
 * Rendering ends with [withoutPrivateParts], which is what keeps signed links and the phone's own
 * address out of reports that users paste into public issues.
 */

/** Device facts worth having in a bug report. */
@Serializable
data class DeviceDiagnostics(
    /** `ro.product.name`, by which OPPO is asked, e.g. `CPH2797EEA`. */
    val model: String,
    /** The bare code, by which catalogues list the model, e.g. `CPH2797`. */
    val modelCode: String = model,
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
    /** The region as the app understands it, or `-`. The next three are what it was read from. */
    val region: String = "",
    /** `ro.vendor.oplus.regionmark`, e.g. `EUEX`. */
    val regionMark: String? = null,
    /** `ro.oplus.image.my_region.type`, e.g. `EUEX_all`. */
    val regionType: String? = null,
    /** `ro.build.oplus_nv_id`. */
    val nvId: String? = null,
)

/** One backend's outcome. [detail] is what it found, or the technical reason why it found nothing. */
@Serializable
data class BackendDiagnostics(
    val label: String,
    val status: Status,
    val detail: String,
) {
    enum class Status { OK, FAIL }
}

/** Everything known at the end of a firmware check. */
@Serializable
data class CheckDiagnostics(
    val appVersion: String = BuildConfig.VERSION_NAME,
    val appVersionCode: Int = BuildConfig.VERSION_CODE,
    /** When the sources had answered, in milliseconds since 1970. */
    val checkedAt: Long? = null,
    val device: DeviceDiagnostics,
    val backends: List<BackendDiagnostics>,
    val winner: String? = null,
    /** How the winner's build compares with the installed one. */
    val relation: String? = null,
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
    appendCheck(this@render, title = "check details")
}.let(::withoutPrivateParts)

fun DownloadDiagnostics.render(error: String): String = buildString {
    appendCheck(check, title = "download failure")
    appendLine()
    appendLine("Download")
    appendLine("  Source       $sourceLabel")
    appendLine("  Expected     $expectedSize bytes" + (expectedMd5?.let { ", md5 $it" } ?: ", no md5"))
    appendLine("  Target       $targetLabel")
    appendLine()
    appendLine("Error")
    error.trim().lines().forEach { appendLine("  $it") }
}.let(::withoutPrivateParts)

/** Of a link only the host stays, because the rest can hold a signature. */
private fun withoutPrivateParts(report: String): String =
    withoutLocalAddress(LINK.replace(report) { "${it.groupValues[1]}/…" })

private val LINK = Regex("""(https?://[^/?#\s]+)[/?#]\S*""")

private fun StringBuilder.appendCheck(check: CheckDiagnostics, title: String) {
    appendLine("OPlus Firmware ${check.appVersion} (${check.appVersionCode}) — $title")
    check.checkedAt?.let { appendLine("Checked at ${Instant.ofEpochMilli(it).truncatedTo(ChronoUnit.SECONDS)}") }
    appendLine()
    appendDevice(check.device)
    appendLine()
    appendLine("Backends")
    val width = check.backends.maxOfOrNull { it.label.length } ?: 0
    check.backends.forEach {
        appendLine("  ${it.label.padEnd(width)}  ${it.status.name.padEnd(4)} ${it.detail}")
    }
    val relation = check.relation?.let { ", compared with the installed build: $it" }.orEmpty()
    appendLine("  -> winner: ${check.winner ?: "none"}$relation")
}

private fun StringBuilder.appendDevice(device: DeviceDiagnostics) {
    appendLine("Device")
    appendLine("  Product      ${device.model}${device.marketName?.let { "  ($it)" } ?: ""}")
    appendLine("  Model code   ${device.modelCode}")
    appendLine("  Firmware     ${device.firmwareVersion ?: "-"}")
    appendLine("  OTA build    ${device.otaBuild ?: "-"}")
    appendLine("  ColorOS      ${device.colorOsVersion ?: "-"}  (RUI ${device.ruiVersion})")
    appendLine("  Android      ${device.androidRelease} (SDK ${device.sdkInt})")
    appendLine("  Region       ${device.region}  (mark ${device.regionMark ?: "-"}, type ${device.regionType ?: "-"})")
    appendLine("  NV id        ${device.nvId ?: "-"}")
}
