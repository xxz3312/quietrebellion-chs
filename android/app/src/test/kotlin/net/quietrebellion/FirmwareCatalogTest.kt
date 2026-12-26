package net.quietrebellion

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class FirmwareCatalogTest {
    @Test fun queryUsesOfficialFieldsAndEncodesBuildSuffix() {
        val uri = FirmwareCatalog.requestUrl("https://services.api.bose.io/example",
            "12345678-1234-1234-1234-123456789abc", "10.12.14+gde0210e", "test")
        assertEquals("/example/update", uri.path)
        assertTrue(uri.rawQuery.contains("firmwareVersion=10.12.14%2Bgde0210e"))
        assertTrue(uri.rawQuery.contains("productType=wolverine"))
        assertTrue(uri.rawQuery.contains("fields=deferrable%2Cmetadata%2CupdateAvailable%2CbaseUrl%2CversionInfo"))
    }

    @Test fun discoveryUsesProductGuid() {
        assertEquals("https://services.api.bose.io/discovery/discover/product/12345678-1234-1234-1234-123456789abc",
            FirmwareCatalog.discoveryUrl("12345678-1234-1234-1234-123456789abc").toASCIIString())
    }

    @Test fun queryRejectsExternalHost() {
        assertThrows(IllegalArgumentException::class.java) {
            FirmwareCatalog.requestUrl("https://services.api.bose.io.example.org/api",
                "12345678-1234-1234-1234-123456789abc", "10.12.14", "test")
        }
    }

    @Test fun productGuidUsesNetworkByteOrder() {
        val bytes = ByteArray(16) { it.toByte() }
        assertEquals("00010203-0405-0607-0809-0a0b0c0d0e0f", FirmwareCatalog.parseGuid(bytes))
        assertEquals("production", FirmwareCatalog.signatureType(3))
        assertEquals("development", FirmwareCatalog.signatureType(2))
    }

    private val guid = "12345678-1234-1234-1234-123456789abc"

    @Test fun directorySupportsRootAndAlternateBoseHost() {
        val url = FirmwareCatalog.requestUrl("https://updates.bose.io/", guid, "10.12.14+gde0210e", "production", true)
        assertEquals("updates.bose.io", url.host)
        assertEquals("/update", url.path)
    }

    @Test fun relativeDirectoryServiceStaysOnOfficialHost() {
        val url = FirmwareCatalog.requestUrl("/example", guid, "10.12.14", "production", true)
        assertEquals("services.api.bose.io", url.host)
        assertEquals("/example/update", url.path)
    }

    @Test fun manualRootServiceDoesNotDuplicateUpdate() {
        val url = FirmwareCatalog.requestUrl("https://services.api.bose.io/update/", guid, "10.12.14", "production")
        assertEquals("/update", url.path)
    }

    @Test fun hostileDirectoryUrlAndUnsafePathsAreRejected() {
        for (base in listOf("https://bose.io.evil.example/", "http://services.api.bose.io/", "//evil.example/",
                "https://services.api.bose.io@evil.example/","https://services.api.bose.io/?token=abc",
                "https://services.api.bose.io/../update", "https://services.api.bose.io/%2e%2e/update")) {
            assertThrows("Unsafe URL must be rejected: $base", IllegalArgumentException::class.java) {
                FirmwareCatalog.requestUrl(base, guid, "10.12.14", "production", true)
            }
        }
    }

    @Test fun noUpdateDoesNotRequirePackageMetadata() {
        assertNull(FirmwareCatalog.parseResponse(JSONObject("""{"updateAvailable":false}""")))
    }

    @Test fun updateResponseValidatesMetadataAndUrl() {
        val json = JSONObject("""{"updateAvailable":true,"versionInfo":"10.12.15","baseUrl":"https://ota.cdn.bose.io/example.bin","metadata":{"CRC":"deadbeef","length":2048}}""")
        val update = FirmwareCatalog.parseResponse(json)!!
        assertEquals(2048L, update.length)
        assertEquals(0xDEADBEEFL, update.crc)
        json.put("baseUrl", "https://example.org/update.bin")
        val error = assertThrows(FirmwareCatalog.Invalid::class.java) { FirmwareCatalog.parseResponse(json) }
        assertEquals("PACKAGE_URL_INVALID", error.reason)
    }

    @Test fun directoryMissingServiceIsDiagnosable() {
        val error = assertThrows(FirmwareCatalog.Invalid::class.java) {
            FirmwareCatalog.serviceBase(JSONObject("""{"services":{}}"""))
        }
        assertEquals("DIRECTORY_OTA_SERVICE_MISSING", error.reason)
    }

    @Test fun crcIsHexadecimal() {
        assertEquals(0x12345678L, FirmwareCatalog.parseCrc("12345678"))
        assertEquals(0xDEADBEEFL, FirmwareCatalog.parseCrc("deadbeef"))
    }
}
