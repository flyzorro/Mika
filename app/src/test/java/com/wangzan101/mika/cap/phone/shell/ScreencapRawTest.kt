package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ScreencapRawTest {
    @Test fun readsHeaderAndRgbaPixels() {
        val bytes = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2).putInt(1).putInt(1).putInt(0)
            .put(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)).array()
        val frame = ScreencapRaw.read(bytes.inputStream())!!
        assertEquals(2, frame.width)
        assertEquals(1, frame.height)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), frame.rgba)
    }

    @Test fun rejectsTruncatedAndUnsupportedFrames() {
        val bytes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2).putInt(1).putInt(1).putInt(0).array()
        assertNull(ScreencapRaw.read(bytes.inputStream()))
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 99)
        assertNull(ScreencapRaw.read(bytes.inputStream()))
    }

    @Test fun rgbxFrameIsOpaqueAndOversizedFrameIsRejected() {
        val bytes = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1).putInt(1).putInt(2).putInt(0).put(byteArrayOf(10, 20, 30, 0)).array()
        assertArrayEquals(byteArrayOf(10, 20, 30, -1), ScreencapRaw.read(bytes.inputStream())!!.rgba)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(0, Int.MAX_VALUE)
        assertNull(ScreencapRaw.read(bytes.inputStream()))
    }
}
