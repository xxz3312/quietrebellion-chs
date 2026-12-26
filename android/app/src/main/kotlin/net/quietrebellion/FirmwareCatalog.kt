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

    // Diagnostic names are stable codes rather than exception messages, which
    // might contain a GUID, API key or a signed download URL.
    enum class Stage { INPUT, DISCOVERY_HTTP, DISCOVERY_RESPONSE, SERVICE_URL, UPDATE_HTTP, UPDATE_RESPONSE }

    internal class Invalid(val reason: String) : IllegalArgumentException(reason)
    class Failure(val stage: Stage, val reason: String) : Exception(reason)
    class HttpError(val stage: Stage, val code: Int) : Exception("HTTP $code")

    private fun requireValid(ok: Boolean, reason: String) {
        if (!ok) throw Invalid(reason)
    }

    private fun officialHost(host: String): Boolean =
        host == "bose.io" || host.endsWith(".bose.io") ||
            host == "bose.com" || host.endsWith(".bose.com")

    /** Relative service paths are accepted only from the official directory. */
    internal fun resolveService(base: String, discovered: Boolean): URI {
        val raw = try { URI(base.trim()) } catch (_: Exception) { throw Invalid("SERVICE_URL_INVALID") }
        val uri = if (discovered && !raw.isAbsolute && raw.rawPath?.startsWith("/") == true &&
            raw.rawAuthority == null) URI("https://services.api.bose.io/").resolve(raw) else raw
        val host = uri.host?.lowercase(java.util.Locale.ROOT).orEmpty()
        requireValid(uri.scheme.equals("https", true), "SERVICE_HTTPS_REQUIRED")
        // A trusted directory may point at a different Bose-owned subdomain.
        // Never send GUID or credentials to a third-party domain or follow redirects.
        requireValid(officialHost(host), "SERVICE_HOST_NOT_BOSE")
        requireValid(discovered || host.endsWith(".api.bose.io"), "MANUAL_SERVICE_HOST_NOT_API")
        val path = uri.path.orEmpty()
        requireValid(uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
            uri.rawQuery == null && uri.fragment == null && uri.normalize().rawPath == uri.rawPath &&
            path.split('/').none { it == "." || it == ".." } && !path.contains('\\'),
            "SERVICE_URL_UNSAFE")
        return uri
    }

    internal fun requestUrl(base: String, productId: String, firmwareVersion: String,
                            signatureType: String, discovered: Boolean = false): URI {
        val uri = resolveService(base, discovered)
        val guid = validatedGuid(productId)
        val firmware = firmwareVersion.trim().trimEnd('\u0000')
        val signature = signatureType.trim()
        requireValid(firmware.matches(Regex("[0-9A-Za-z.+_-]{1,80}")), "FIRMWARE_VERSION_INVALID")
        requireValid(signature.matches(Regex("[A-Za-z0-9_-]{1,64}")), "SIGNATURE_TYPE_INVALID")
        // Root-only services are valid: append /update once.
        val endpoint = uri.toASCIIString().trimEnd('/').let { if (it.endsWith("/update")) it else "$it/update" }
        val query = linkedMapOf("productID" to guid, "productType" to PRODUCT_TYPE,
            "firmwareVersion" to firmware, "fields" to FIELDS, "signatureType" to signature)
            .entries.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }
        return URI("$endpoint?$query")
    }

    private fun validatedGuid(value: String): String {
        val guid = try { UUID.fromString(value.trim()).toString() }
            catch (_: IllegalArgumentException) { throw Invalid("DEVICE_GUID_INVALID") }
        requireValid(guid.equals(value.trim(), true), "DEVICE_GUID_INVALID")
        return guid
    }

    internal fun discoveryUrl(guid: String): URI = URI(
        "https://services.api.bose.io/discovery/discover/product/" + validatedGuid(guid))

    internal fun serviceBase(json: JSONObject): String {
        val services = json.optJSONObject("services") ?: throw Invalid("DIRECTORY_SERVICES_MISSING")
        val service = services.optJSONObject(DIRECTORY_SERVICE) ?: throw Invalid("DIRECTORY_OTA_SERVICE_MISSING")
        val url = service.optString("url", "")
        requireValid(url.isNotBlank() && url != "null", "DIRECTORY_OTA_URL_MISSING")
        return url
    }

    internal fun parseCrc(value: String): Long {
        val hex = value.trim().lowercase(java.util.Locale.ROOT).removePrefix("0x")
        requireValid(hex.matches(Regex("[0-9a-f]{1,8}")), "PACKAGE_CRC_INVALID")
        return hex.toLong(16)
    }

    internal fun parseResponse(json: JSONObject): Update? {
        requireValid(json.has("updateAvailable") && !json.isNull("updateAvailable"), "UPDATE_FLAG_MISSING")
        val available = try { json.getBoolean("updateAvailable") }
            catch (_: Exception) { throw Invalid("UPDATE_FLAG_INVALID") }
        if (!available) return null
        val version = json.optString("versionInfo", "").trim()
        requireValid(version.matches(Regex("[0-9A-Za-z.+_-]{1,80}")), "UPDATE_VERSION_INVALID")
        val url = try { FirmwareDownload.validateUrl(json.optString("baseUrl", "")).toASCIIString() }
            catch (_: Exception) { throw Invalid("PACKAGE_URL_INVALID") }
        val metadata = json.optJSONObject("metadata") ?: throw Invalid("PACKAGE_METADATA_MISSING")
        val length = metadata.optLong("length", -1)
        requireValid(length in 1..MAX_BYTES, "PACKAGE_LENGTH_INVALID")
        return Update(version, url, parseCrc(metadata.optString("CRC", "")), length,
            json.optBoolean("deferrable", false))
    }

    private suspend fun <T> at(stage: Stage, block: suspend () -> T): T {
        try {
            return block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: HttpError) {
            throw e
        } catch (e: Failure) {
            throw e
        } catch (e: Invalid) {
            throw Failure(stage, e.reason)
        } catch (e: Exception) {
            // Class name is safe; the exception message might contain sensitive input.
            throw Failure(stage, e.javaClass.simpleName)
        }
    }

    suspend fun check(base: String, guid: String, version: String, signatureType: String, apiKey: String,
                      progress: suspend (Stage) -> Unit = {}): Update? = withContext(Dispatchers.IO) {
        progress(Stage.INPUT)
        at(Stage.INPUT) {
            validatedGuid(guid)
            requireValid(apiKey.length <= 1024 && apiKey.none { it.isISOControl() }, "API_KEY_FORMAT_INVALID")
            requireValid(version.trim().trimEnd('\u0000').matches(Regex("[0-9A-Za-z.+_-]{1,80}")), "FIRMWARE_VERSION_INVALID")
            requireValid(signatureType.trim().matches(Regex("[A-Za-z0-9_-]{1,64}")), "SIGNATURE_TYPE_INVALID")
        }
        val automatic = base.isBlank()
        val discovered = if (automatic) {
            progress(Stage.DISCOVERY_HTTP)
            val directory = at(Stage.DISCOVERY_HTTP) { fetchJson(discoveryUrl(guid), apiKey, Stage.DISCOVERY_HTTP) }
            progress(Stage.DISCOVERY_RESPONSE)
            at(Stage.DISCOVERY_RESPONSE) { serviceBase(directory) }
        } else base
        progress(Stage.SERVICE_URL)
        val url = at(Stage.SERVICE_URL) { requestUrl(discovered, guid, version, signatureType, automatic) }
        progress(Stage.UPDATE_HTTP)
        val response = at(Stage.UPDATE_HTTP) { fetchJson(url, apiKey, Stage.UPDATE_HTTP) }
        progress(Stage.UPDATE_RESPONSE)
        at(Stage.UPDATE_RESPONSE) { parseResponse(response) }
    }

    private suspend fun fetchJson(url: URI, apiKey: String, stage: Stage): JSONObject {
        val conn = url.toURL().openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            if (stage == Stage.DISCOVERY_HTTP) {
                conn.setRequestProperty("X-Api-Version", "1")
                // Identify this independent client, not the official Bose APK.
                conn.setRequestProperty("x-software-version", "0.11")
            }
            if (apiKey.isNotBlank()) conn.setRequestProperty("x-api-key", apiKey.trim())
            val code = conn.responseCode
            if (code != 200) throw HttpError(stage, code)
            val data = java.io.ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buffer = ByteArray(4096)
                while (true) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(data.size() + count <= MAX_JSON) { "Response too large" }
                    data.write(buffer, 0, count)
                }
            }
            return try { JSONObject(data.toString("UTF-8")) }
            catch (_: org.json.JSONException) {
                throw Failure(if (stage == Stage.DISCOVERY_HTTP) Stage.DISCOVERY_RESPONSE else Stage.UPDATE_RESPONSE,
                    "RESPONSE_JSON_INVALID")
            }
        } finally {
            conn.disconnect()
        }
    }
}
