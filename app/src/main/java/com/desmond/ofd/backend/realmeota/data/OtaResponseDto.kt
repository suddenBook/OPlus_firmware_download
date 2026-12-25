package com.desmond.ofd.backend.realmeota.data

import com.desmond.ofd.backend.BuildVersion
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** Decrypted server response. Many fields are optional; mark all nullable for safety. */
@Serializable
data class OtaResponseDto(
    val realOtaVersion: String? = null,
    val versionName: String? = null,
    val realOsVersion: String? = null,
    val osVersion: String? = null,
    val androidVersion: String? = null,
    val realAndroidVersion: String? = null,
    val securityPatch: String? = null,
    val securityPatchVendor: String? = null,
    val components: List<Component> = emptyList(),
    val componentAssembleType: Boolean? = null,
    /**
     * "GKA" download-authorization mode. When `1`, the CDN requires a hardware-backed
     * ECDSA attestation (Android KeyStore, alias `intelligent-brain`) on the download
     * request that a non-device client cannot produce — so the package is undownloadable
     * off-device. `0`/absent = "OCS" mode, downloadable with the `userId` header alone.
     */
    val gkaReq: Int? = null,
    val panelUrl: String? = null,
    val isRecruit: Boolean? = null,
    val checkFailReason: String? = null,
    val publishedTime: Long? = null,
    val rid: String? = null,
    val versionCode: Int? = null,
    val nvId16: String? = null,
    val aid: String? = null,
) {
    /** The build that is offered. If its name is missing, OPPO's internal version has to do for that, too. */
    val build: BuildVersion?
        get() = listOfNotNull(versionName, realOtaVersion).firstOrNull { it.isNotBlank() }?.let { BuildVersion(it, realOtaVersion) }
}

@Serializable
data class Component(
    val componentName: String,
    val componentVersion: String? = null,
    val componentId: String? = null,
    val componentPackets: ComponentPacket,
)

@Serializable
data class ComponentPacket(
    val url: String = "",
    val manualUrl: String? = null,
    val md5: String,
    val size: String,
    val type: String? = null,
    val id: String? = null,
    val vabInfo: JsonElement? = null,
)
