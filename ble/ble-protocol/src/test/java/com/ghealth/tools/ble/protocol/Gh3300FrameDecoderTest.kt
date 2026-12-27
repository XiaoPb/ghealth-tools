package com.ghealth.tools.ble.protocol

import com.ghealth.tools.ble.protocol.gh3300.Gh3300FrameDecoder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import com.ghealth.tools.ble.protocol.gh3036.DecodeException

class Gh3300FrameDecoderTest {
    @Test
    fun `frames without a device clock receive a timestamp in epoch milliseconds`() {
        // Zigzag varints for header 0x60 (frame ID and function ID), frame 7, HR.
        val packet = byteArrayOf(0xC0.toByte(), 0x01, 0x0E, 0x02)
        val before = System.currentTimeMillis()
        val frame = Gh3300FrameDecoder().decode(packet).single()
        val after = System.currentTimeMillis()

        assertEquals(7, frame.frameCnt)
        assertTrue(frame.timestamp in before..after, "Unexpected timestamp ${frame.timestamp}")
    }

    @Test
    fun `invalid array length must not shift subsequent fields`() {
        assertThrows<DecodeException> {
            Gh3300FrameDecoder().decode(byteArrayOf(2, 1))
        }
    }
}
