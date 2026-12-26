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

    @Test fun queryRejectsExternalHost() {
        assertThrows(IllegalArgumentException::class.java) {
            FirmwareCatalog.requestUrl("https://services.api.bose.io.example.org/api",
                "12345678-1234-1234-1234-123456789abc", "10.12.14", "test")
        }
    }

    @Test fun crcIsHexadecimal() {
        assertEquals(0x12345678L, FirmwareCatalog.parseCrc("12345678"))
        assertEquals(0xDEADBEEFL, FirmwareCatalog.parseCrc("deadbeef"))
    }
}
