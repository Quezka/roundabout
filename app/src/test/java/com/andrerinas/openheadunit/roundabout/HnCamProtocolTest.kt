package com.andrerinas.openheadunit.roundabout

import com.andrerinas.openheadunit.roundabout.rearcam.FrameAssembler
import com.andrerinas.openheadunit.roundabout.rearcam.HnCamProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HnCamProtocolTest {
    private fun packet(frame: Int, index: Int, count: Int, payload: ByteArray) =
        byteArrayOf(3, 0, frame.toByte(), index.toByte(), count.toByte(), 0, 0, 0, 0) + payload

    @Test fun cipherRoundTrip() {
        val plain = ByteArray(10) { (it * 37 - 5).toByte() }
        val enc = HnCamProtocol.encrypt(plain)
        assertFalse(plain.contentEquals(enc))
        assertArrayEquals(plain, HnCamProtocol.decrypt(enc))
    }

    @Test fun authHeader() {
        val a = HnCamProtocol.auth(ByteArray(10))
        assertEquals(14, a.size)
        assertArrayEquals(byteArrayOf(20, 1, 0xC0.toByte(), 0x41), a.copyOf(4))
    }

    @Test fun cameraSsid() {
        assertTrue(HnCamProtocol.isCameraSsid("\"MRT-WifiCamera_123456\""))
        assertTrue(HnCamProtocol.isCameraSsid("MRT-WifiCamera_9"))
        assertFalse(HnCamProtocol.isCameraSsid("MRT-WifiCamera_"))
        assertFalse(HnCamProtocol.isCameraSsid("HomeWifi"))
    }

    @Test fun assemblesFrameInOrder() {
        val asm = FrameAssembler()
        val a = packet(7, 0, 2, byteArrayOf(1, 2, 3))
        val b = packet(7, 1, 2, byteArrayOf(4, 5))
        assertEquals(-1, asm.add(a, a.size))
        assertEquals(5, asm.add(b, b.size))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), asm.frameBytes.copyOf(5))
    }

    @Test fun dropsFrameWithGap() {
        val asm = FrameAssembler()
        val a = packet(1, 0, 3, byteArrayOf(1))
        val c = packet(1, 2, 3, byteArrayOf(3))
        asm.add(a, a.size)
        assertEquals(-1, asm.add(c, c.size))
        // next frame still fine
        val d = packet(2, 0, 1, byteArrayOf(9, 9))
        assertEquals(2, asm.add(d, d.size))
    }

    @Test fun ignoresAudioAndOtherFrameIds() {
        val asm = FrameAssembler()
        val audio = byteArrayOf(4, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2)
        assertEquals(-1, asm.add(audio, audio.size))
        val a = packet(5, 0, 2, byteArrayOf(1))
        val other = packet(6, 1, 2, byteArrayOf(2))
        asm.add(a, a.size)
        assertEquals(-1, asm.add(other, other.size))
    }
}
