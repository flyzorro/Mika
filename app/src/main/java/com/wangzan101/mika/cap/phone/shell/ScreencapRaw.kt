package com.wangzan101.mika.cap.phone.shell

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Android screencap 的原始头部与 RGBA 像素，不接受异常尺寸或截断的画面。 */
internal object ScreencapRaw {
    data class Frame(val width: Int, val height: Int, val rgba: ByteArray)

    fun read(input: InputStream): Frame? {
        return try {
            val source = DataInputStream(input)
            val header = ByteArray(16).also(source::readFully)
            val values = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val width = values.int
            val height = values.int
            val format = values.int
            values.int // Android 12 的 dataspace
            val pixels = width.toLong() * height
            if (width <= 0 || height <= 0 || pixels > 16_000_000 || format !in 1..2) return null
            val rgba = ByteArray((pixels * 4).toInt()).also(source::readFully)
            if (format == 2) for (i in 3 until rgba.size step 4) rgba[i] = 0xff.toByte()
            Frame(width, height, rgba)
        } catch (_: Exception) { null }
    }
}
