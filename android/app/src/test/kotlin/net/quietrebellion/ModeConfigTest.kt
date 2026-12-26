package net.quietrebellion

import org.junit.Assert.*
import org.junit.Test

class ModeConfigTest {
    private fun mode(index: Int, prompt: Int, editable: Boolean, configured: Boolean, name: ByteArray) =
        ByteArray(48).apply {
            this[0] = index.toByte()
            this[2] = prompt.toByte()
            this[3] = if (editable) 1 else 0
            this[4] = if (configured) 1 else 0
            name.copyInto(this, 6)
        }

    @Test fun presetUsesKnownName() {
        assertEquals(1 to "Aware", QcUltra2.parseModeConfigBasic(mode(1, 2, false, false, byteArrayOf(-1))))
    }
    @Test fun unconfiguredSlotIsNotShown() {
        assertNull(QcUltra2.parseModeConfigBasic(mode(5, 0, true, false, byteArrayOf(-1))))
    }
    @Test fun invalidNameUsesVoicePrompt() {
        assertEquals(4 to (QcUltra2.PROMPT_PREFIX + "12"),
            QcUltra2.parseModeConfigBasic(mode(4, 12, true, true, byteArrayOf(-1))))
    }
    @Test fun userNamePreserved() {
        assertEquals(4 to "我的模式", QcUltra2.parseModeConfigBasic(mode(4, 12, true, true, "我的模式".toByteArray())))
    }
    @Test fun unknownNameDoesNotRenderReplacement() {
        assertEquals(4 to QcUltra2.UNKNOWN_MODE, QcUltra2.parseModeConfigBasic(mode(4, 0, true, true, byteArrayOf(-1))))
    }
}
