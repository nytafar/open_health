package md.thomas.openoura.serversync

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import java.net.URI
import java.security.MessageDigest

/** The payload format, shared with `crates/oura-cli/src/receive.rs`. See docs/server-sync.md. */
internal const val FORMAT_VERSION = 1

internal val ServerSyncJson = Json { ignoreUnknownKeys = true }

/** One row of `events`. The body travels raw; the server decodes it. */
@Serializable
internal data class EventRow(
    @Transient val id: Long = 0,
    val serial: String,
    val tag: Int,
    @SerialName("ring_timestamp") val ringTimestamp: Long,
    val body: String,
    @SerialName("captured_unix") val capturedUnix: Long,
) {
    fun fingerprint() = fingerprint("$serial|$tag|$ringTimestamp|$body")
}

/** One row of `phone_anchors`: without these the server cannot date every night. */
@Serializable
internal data class AnchorRow(
    @Transient val id: Long = 0,
    val serial: String,
    @SerialName("ring_timestamp") val ringTimestamp: Long,
    @SerialName("unix_time") val unixTime: Long,
    @SerialName("captured_unix") val capturedUnix: Long,
) {
    fun fingerprint() = fingerprint("$serial|$ringTimestamp|$unixTime")
}

@Serializable
internal data class DeviceRow(
    val serial: String,
    @SerialName("hardware_id") val hardwareId: String?,
    val firmware: String?,
    @SerialName("api_version") val apiVersion: String?,
    val mac: String?,
    @SerialName("product_code") val productCode: String?,
    @SerialName("updated_unix") val updatedUnix: Long,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class RingDataBatch(
    @EncodeDefault val version: Int = FORMAT_VERSION,
    val devices: List<DeviceRow>,
    val events: List<EventRow>,
    @SerialName("phone_anchors") val phoneAnchors: List<AnchorRow>,
) {
    fun encode(): ByteArray =
        ServerSyncJson.encodeToString(serializer(), this).toByteArray(Charsets.UTF_8)
}

@Serializable
internal data class RingCounts(
    val serial: String,
    val events: Long,
    @SerialName("phone_anchors") val phoneAnchors: Long,
)

@Serializable
internal data class ServerStatus(val rings: List<RingCounts>)

/**
 * How far one table has been acknowledged: the last row id, plus a fingerprint of that row.
 * Ids start over when the local database is reset, so an id alone could skip new rows.
 */
internal data class Marker(val id: Long, val fingerprint: String) {
    companion object {
        val START = Marker(0, "")
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

private fun fingerprint(row: String): String =
    MessageDigest.getInstance("SHA-256").digest(row.toByteArray(Charsets.UTF_8)).copyOf(8).toHex()

/**
 * The server address without a trailing slash, or null if it cannot be used. Only https:
 * the token and the health data must not cross a network in the clear.
 */
internal fun normalizeServerUrl(input: String): String? {
    val uri = runCatching { URI(input.trim().trimEnd('/')) }.getOrNull() ?: return null
    if (!"https".equals(uri.scheme, ignoreCase = true) || uri.host.isNullOrEmpty()) return null
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
    return uri.toString()
}
