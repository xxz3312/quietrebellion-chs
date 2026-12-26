package net.quietrebellion

import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.zip.CRC32
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Opt-in cache only. Does not flash, authorize, or send anything to the headphone. */
object FirmwareDownload {
    private const val OTA_HOST = "ota.cdn.bose.io"
    private const val MAX_BYTES = 256L * 1024 * 1024

    internal fun validateUrl(value: String): URI {
        val uri = URI(value.trim())
        require(uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals(OTA_HOST, ignoreCase = true) &&
            uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
            !uri.rawPath.isNullOrBlank() && uri.rawPath != "/" && uri.fragment == null) {
            "Expected an HTTPS file URL on ota.cdn.bose.io"
        }
        return uri
    }

    internal fun validateHash(value: String): String {
        val hash = value.trim().lowercase(java.util.Locale.ROOT)
        require(hash.matches(Regex("[0-9a-f]{64}"))) { "Expected a 64-character SHA-256" }
        return hash
    }

    suspend fun download(cacheDir: File, url: String, expectedHash: String): File =
        downloadChecked(cacheDir, url, validateHash(expectedHash), null, null)

    internal suspend fun downloadCatalog(cacheDir: File, update: FirmwareCatalog.Update): File =
        downloadChecked(cacheDir, update.url, null, update.crc, update.length)

    private suspend fun downloadChecked(cacheDir: File, url: String, hash: String?, expectedCrc: Long?, expectedLength: Long?): File = withContext(Dispatchers.IO) {
        val uri = validateUrl(url)
        val directory = File(cacheDir, "firmware").apply { mkdirs() }
        check(directory.isDirectory)
        val temporary = File.createTempFile("ota-", ".part", directory)
        try {
            val connection = uri.toURL().openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                check(status == 200) { "HTTP $status (redirects are not followed)" }
                val length = connection.contentLengthLong
                check(length == -1L || length in 1..MAX_BYTES) { "Invalid firmware length" }
                if (expectedLength != null && length != -1L) check(length == expectedLength) { "Unexpected firmware length" }
                val digest = MessageDigest.getInstance("SHA-256")
                val crc = CRC32()
                var total = 0L
                connection.inputStream.use { input ->
                    temporary.outputStream().use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count == -1) break
                            total += count
                            check(total <= MAX_BYTES) { "Firmware exceeds download limit" }
                            if (expectedLength != null) check(total <= expectedLength)
                            digest.update(buffer, 0, count)
                            crc.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    }
                }
                check(total > 0 && (length == -1L || length == total)) { "Incomplete firmware" }
                val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                if (hash != null) check(actual == hash) { "SHA-256 mismatch" }
                if (expectedLength != null) check(total == expectedLength) { "Firmware length mismatch" }
                if (expectedCrc != null) check(crc.value == expectedCrc) { "CRC32 mismatch" }
                val target = File(directory, "bose-$actual.bin")
                coroutineContext.ensureActive()
                check(temporary.renameTo(target)) { "Unable to save verified firmware" }
                target
            } finally {
                connection.disconnect()
            }
        } finally {
            temporary.delete()
        }
    }
}
