package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.screen.uistate.RawFrame
import kotlinx.serialization.json.*
import java.io.*
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** 提示看屏的逐帧记录。只存识别用像素和原始认牌结果，相邻帧用无损差分。 */
internal class JjHintReplay(private val directory: () -> File?) {
    private var file: File? = null
    private var hand: Int? = null
    private var createdAt = 0L
    private var lastAt: Long? = null
    private var previousFrame: RawFrame? = null
    private var previousJson: String? = null
    private var bands = emptyMap<Int, List<IntRange>>()
    private var bytesWritten = 0L
    private var full = false

    fun record(index: Int?, at: Long, frame: RawFrame, cards: List<JjCard>?, rawJson: String? = null) {
        runCatching {
            if (index != null && hand == null && file != null && lastAt == at) { hand = index; return }
            val dir = directory() ?: return
            if (!dir.isDirectory && !dir.mkdirs()) return
            if (file == null || index != null && hand != null && index != hand) {
                createdAt = maxOf(System.currentTimeMillis(), createdAt + 1)
                file = File(dir, "hint-replay-$createdAt-${UUID.randomUUID()}.gz")
                previousFrame = null
                previousJson = null
                bytesWritten = 0
                full = false
                dir.listFiles()?.filter { it.name.startsWith("hint-replay-") && it.name.endsWith(".gz") }
                    ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
                    ?.drop(4)?.forEach { it.delete() }
            }
            if (index != null) hand = index
            if (full) return
            val json = rawJson ?: cards?.let { list -> buildJsonObject {
                put("cards", buildJsonArray { list.forEach { card -> add(buildJsonObject {
                    put("rank", card.rank)
                    put("box", buildJsonArray { add(card.x0); add(card.y0); add(card.x1); add(card.y1) })
                    put("score", card.score)
                }) } })
            }.toString() } ?: "null"
            val previous = previousFrame?.takeIf { it.width == frame.width && it.height == frame.height }
            if (previous == null) bands = JjDdzScreen.replayBands(frame.width)
            val compressed = ByteArrayOutputStream()
            DataOutputStream(BufferedOutputStream(GZIPOutputStream(compressed))).use { out ->
                out.writeLong(DELTA_FRAME)
                out.writeLong(at)
                out.writeInt(frame.width)
                out.writeInt(frame.height)
                val rows = bands.filterKeys { frame.row(it) != null }
                out.writeInt(rows.size)
                for ((y, ranges) in rows) {
                    val pixels = frame.row(y)!!
                    val prior = previous?.row(y)
                    out.writeInt(y)
                    out.writeInt(ranges.size)
                    for (range in ranges) {
                        out.writeInt(range.first)
                        out.writeInt(range.last)
                        for (x in range) out.writeInt(pixels[x] - (prior?.get(x) ?: 0))
                    }
                }
                out.writeBoolean(json != previousJson)
                if (json != previousJson) out.writeUTF(json)
            }
            if (bytesWritten + compressed.size() > MAX_BYTES) {
                full = true
                println("JJTRACE hint_replay_limit bytes=$bytesWritten")
                return
            }
            FileOutputStream(file!!, true).use(compressed::writeTo)
            bytesWritten += compressed.size()
            file!!.setLastModified(createdAt)
            previousFrame = frame
            previousJson = json
            lastAt = at
        }.onFailure { println("JJTRACE hint_replay_error ${it.message}") }
    }

    data class Sample(val at: Long, val frame: RawFrame, val cards: List<JjCard>?)

    companion object {
        private const val DELTA_FRAME = -2L
        private const val MAX_BYTES = 5_000_000L

        /** 供回放测试直接读取，保留原始采样时间及识牌失败。 */
        fun read(file: File): List<Sample> = read(file.inputStream())

        fun read(stream: InputStream): List<Sample> {
            val samples = mutableListOf<Sample>()
            var json = "null"
            DataInputStream(BufferedInputStream(GZIPInputStream(stream))).use { input ->
                while (true) {
                    try {
                        val header = input.readLong()
                        val delta = header == DELTA_FRAME
                        val at = if (delta) input.readLong() else header
                        val width = input.readInt(); val height = input.readInt()
                        val previous = samples.lastOrNull()?.frame?.takeIf { it.width == width && it.height == height }
                        val rows = buildMap {
                            repeat(input.readInt()) {
                                val y = input.readInt()
                                val pixels = if (delta) {
                                    val prior = previous?.row(y)
                                    val row = IntArray(width).also { row ->
                                        repeat(input.readInt()) {
                                            val x0 = input.readInt()
                                            val x1 = input.readInt()
                                            for (x in x0..x1) row[x] = input.readInt() + (prior?.get(x) ?: 0)
                                        }
                                    }
                                    if (prior != null && row.contentEquals(prior)) prior else row
                                } else IntArray(width) { input.readInt() }
                                put(y, pixels)
                            }
                        }
                        if (!delta || input.readBoolean()) json = input.readUTF()
                        samples += Sample(at, RawFrame(width, height, rows), if (json == "null") null else JjCards.parse(json))
                    } catch (_: EOFException) { break }
                }
            }
            return samples
        }
    }
}
