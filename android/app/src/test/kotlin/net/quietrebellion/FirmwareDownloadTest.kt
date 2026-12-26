package net.quietrebellion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FirmwareDownloadTest {
    @Test fun acceptsOfficialHttpsFile() {
        assertEquals("ota.cdn.bose.io",
            FirmwareDownload.validateUrl("https://ota.cdn.bose.io/package.bin").host)
    }
    @Test fun rejectsOtherHostsAndInsecureUrls() {
        listOf("http://ota.cdn.bose.io/package.bin",
            "https://ota.cdn.bose.io.attacker.example/package.bin",
            "https://ota.cdn.bose.io@attacker.example/package.bin",
            "https://attacker.example@ota.cdn.bose.io/package.bin",
            "https://ota.cdn.bose.io:8443/package.bin",
            "https://ota.cdn.bose.io/").forEach { url ->
            assertThrows(IllegalArgumentException::class.java) { FirmwareDownload.validateUrl(url) }
        }
    }
    @Test fun requiresExactHash() {
        assertEquals("a".repeat(64), FirmwareDownload.validateHash("A".repeat(64)))
        assertThrows(IllegalArgumentException::class.java) { FirmwareDownload.validateHash("abc") }
        assertThrows(IllegalArgumentException::class.java) { FirmwareDownload.validateHash("g".repeat(64)) }
    }
}
