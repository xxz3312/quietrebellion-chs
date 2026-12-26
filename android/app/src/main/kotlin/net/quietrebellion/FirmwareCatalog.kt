package net.quietrebellion

import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Bose 13.4.2 no-account OTG availability request, reconstructed from the
 * supplied APK's interface and models. The service base is provisioned by
 * svc-naota-update-service, not hardcoded; no Bose credentials are bundled.
 * The device GUID and signature type must come from the actual device.
 */
internal object FirmwareCatalog {
    const val DIRECTORY_SERVICE = "svc-naota-update-service"
    const val PRODUCT_TYPE = "wolverine"
    private const val FIELDS = "deferrable,metadata,updateAvailable,baseUrl,versionInfo"
    private const val MAX_JSON = 256 * 1024
    internal const val MAX_BYTES = 256L * 1024 * 1024

    data class Update(val version: String, val url: String, val crc: Long, val length: Long, val deferrable: Boolean)

    internal fun parseGuid(payload: ByteArray): String {
        require(payload.size == 16 && payload.any { it != 0.toByte() })
        val hex = payload.joinToString("") { "%02x".format(it.toInt() and 255) }
        return listOf(hex.substring(0, 8), hex.substring(8, 12), hex.substring(12, 16),
            hex.substring(16, 20), hex.substring(20)).joinToString("-")
    }

    internal fun signatureType(value: Int): String = when (value) {
        2 -> "development"
        3 -> "production"
        else -> error("Unsupported OTP type")
    }

    internal fun requestUrl(base: String, productId: String, firmwareVersion: String, signatureType: String): URI {
        val uri = URI(base.trim())
        val host = uri.host?.lowercase(java.util.Locale.ROOT).orEmpty()
        require(uri.scheme.equals("https", true) && host.endsWith(".api.bose.io") &&
            uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
            uri.rawQuery == null && uri.fragment == null) { "Expected an official Bose API service base" }
        val guid = UUID.fromString(productId.trim()).toString()
        require(guid.equals(productId.trim(), true)) { "Expected device GUID" }
        require(firmwareVersion.matches(Regex("[0-9A-Za-z.+_-]{1,80}"))) { "Missing device firmware version" }
        require(signatureType.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "Missing device signature type" }
        val path = uri.rawPath.orEmpty().trimEnd('/')
        require(path.isNotBlank()) { "Expected service base path from directory" }
        val endpoint = uri.toASCIIString().trimEnd('/').let { if (it.endsWith("/update")) it else "$it/update" }
        val query = linkedMapOf("productID" to guid, "productType" to PRODUCT_TYPE,
            "firmwareVersion" to firmwareVersion, "fields" to FIELDS, "signatureType" to signatureType)
            .entries.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }
        return URI("$endpoint?$query")
    }

    internal fun parseCrc(value: String): Long {
        val hex = value.trim().lowercase(java.util.Locale.ROOT).removePrefix("0x")
        require(hex.matches(Regex("[0-9a-f]{1,8}"))) { "Invalid CRC32" }
        return hex.toLong(16)
    }

    internal fun parseResponse(json: JSONObject): Update? {
        if (!json.getBoolean("updateAvailable")) return null
        val version = json.getString("versionInfo")
        require(version.matches(Regex("[0-9A-Za-z.+_-]{1,80}")))
        val url = FirmwareDownload.validateUrl(json.getString("baseUrl")).toASCIIString()
        val metadata = json.getJSONObject("metadata")
        val length = metadata.getLong("length")
        require(length in 1..MAX_BYTES)
        return Update(version, url, parseCrc(metadata.getString("CRC")), length,
            json.optBoolean("deferrable", false))
    }

    suspend fun check(base: String, guid: String, version: String, signatureType: String, apiKey: String): Update? =
        withContext(Dispatchers.IO) {
            val url = requestUrl(base, guid, version, signatureType)
            require(apiKey.length <= 1024 && apiKey.none { it.isISOControl() })
            val conn = url.toURL().openConnection() as HttpsURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15_000
                conn.readTimeout = 15_000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "application/json")
                if (apiKey.isNotBlank()) conn.setRequestProperty("x-api-key", apiKey.trim())
                val code = conn.responseCode
                if (code != 200) throw HttpError(code)
                val data = java.io.ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        coroutineContext.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        check(data.size() + count <= MAX_JSON) { "Response too large" }
                        data.write(buffer, 0, count)
                    }
                }
                parseResponse(JSONObject(data.toString("UTF-8")))
            } finally {
                conn.disconnect()
            }
        }
    class HttpError(val code: Int) : Exception("HTTP $code")
}
