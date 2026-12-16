package dev.mtmux.orca

import java.util.HexFormat
import kotlin.test.*

class MobileEncryptionTest {
    private val hex = HexFormat.of()
    private val hash = hex.parseHex("ca6385f8bbf64a223fdd59587bfb67e2373891ce9e6d85ab41df8b7a20a168e3")

    // stablyai/orca v1.4.309, mobile-e2ee-v2-fixtures.ts, MOBILE_E2EE_V2_VECTOR.
    private fun keys() = deriveSessionKeys(ByteArray(32) { 5 }, ByteArray(32) { 2 }, ByteArray(32) { 4 }, hash)

    @Test fun upstreamSessionKeys() {
        assertEquals(
            "df17ff534df77fd3a30999f4e6200c8fcedefbb15d369301ca62c3cdfea9559a" +
                "71365fcf8212a6d63caf909ee28de3c8f689682ef298a374136055e0ab1cde4a" +
                "339ae1f2bdff63481857d2813c2f19dd1f5aa4824705d5e5daeb25dae7b9196e",
            hex.formatHex(keys())
        )
    }

    @Test fun oversizeRejectionPreservesSequence() {
        val encryption = MobileEncryption(hash, keys())
        val limit = 768 * 1024 - 128
        assertFailsWith<IllegalArgumentException> { encryption.seal(ByteArray(limit + 1)) }
        val frame = encryption.seal(ByteArray(limit))
        assertTrue(frame.base64().length <= 1024 * 1024)
        assertEquals("339a02000000000000000000", hex.formatHex(frame, 0, 12))
        assertFailsWith<IllegalArgumentException> { encryption.open(frame) }
        assertEquals("339a02010000000000000001", hex.formatHex(encryption.seal(byteArrayOf(1), true), 0, 12))
    }
}
