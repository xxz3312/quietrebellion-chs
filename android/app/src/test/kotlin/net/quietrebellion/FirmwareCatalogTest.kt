package net.quietrebellion

import org.junit.Assert.*
import org.junit.Test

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

    @Test fun crcIsHexadecimal() {
        assertEquals(0x12345678L, FirmwareCatalog.parseCrc("12345678"))
        assertEquals(0xDEADBEEFL, FirmwareCatalog.parseCrc("deadbeef"))
    }
}
